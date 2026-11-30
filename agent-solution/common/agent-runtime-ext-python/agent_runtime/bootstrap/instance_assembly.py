# coding: utf-8

"""单实例装配：从 `create_a2a_app` 闭包原样抽出（Feat-Func-037b §4.3）。

本模块是「把闭包拆成 `assemble_instance`」这一步的落点（§4.1 关键判断 2）：
旧入口调它一次，托管入口按登记顺序每实例调一次——**两条路径共用同一份装配
逻辑**，才能保证托管实例与单实例的对象图一致；复制一份必然漂移（上游同样是
提取原有的创建逻辑、不复制执行算法）。

## 职责边界（§4.3.2 的三列分工）

- `assemble_instance`：**原样抽出**的部分。输入是已经造好的部件
  （`InstanceSpec` 加 `InstanceComponents` 加 `ProcessShared`），行为与抽取前逐字
  相同——编排器、执行器、任务存储（含对外视图与批二装饰）、协议库请求处理器、
  续跑件、等待窗口包装、回调接收器、静态 Card 的绑定。零影响判据：
  `tests/test_single_instance_baseline.py` 对抽取前录下的可观察面（路由表、
  三种来源的 Card、`app.state` 键集、`lifespan_context` 读取形状、开启轨迹时的
  返回类型、`create_a2a_app` 签名）逐字比较，另加全量既有单测集一个用例都不改。
- `build_instance_components`（托管入口专用，§4.3.2 中列）：**新写**的部分，把
  今天由参考宿主私有函数完成的部件构造搬进 SDK——批次执行器、任务存储、推送
  配置存储与投递件、会话请求快照存储、活跃任务跟踪器、批二链路。旧入口不调用它
  （旧入口的部件仍由宿主传入）。
- **外壳**（`create_a2a_app`：做一次；托管入口：进程做一次）：契约校验、批一轨迹
  装配、就绪视图、准入闸、路由组装、`FastAPI` 对象与生命周期、准入与大小预检、
  状态导出、根跨度包装、日志身份装配。

装配在构建应用时同步完成，失败即抛出原异常（§4.3.1）：装配期不启动任何后台
任务、不开外部连接，所以装配期登记的清理动作都是同步的——第 k 个实例装配抛出
时，已装配的前 k-1 个实例的同步清理动作按逆序执行，原异常原样传出（T34）；
需要异步关闭的件只在生命周期里启动、只在生命周期里关闭。
"""

from __future__ import annotations

import logging
from dataclasses import dataclass, field
from typing import Any, Callable, Optional, cast

from a2a.server.request_handlers import DefaultRequestHandler
from a2a.server.tasks import InMemoryTaskStore

from agent_runtime.adapters.a2a_wire import MIXED_DELEGATION_INTERRUPTS
from agent_runtime.adapters.call_context import system_call_context
from agent_runtime.adapters.inbound.a2a.admission_lease import LeaseCarryingContextBuilder
from agent_runtime.adapters.inbound.a2a.conversation_cleanup import TaskStoreConversationCleanup
from agent_runtime.adapters.inbound.a2a.executor import (
    A2AAgentExecutor,
    A2ATaskContinuation,
)
from agent_runtime.adapters.inbound.a2a.part_rules import guarded_jsonrpc_routes
from agent_runtime.adapters.inbound.a2a.push_receiver import (
    CallbackAuthorizer,
    PushCallbackReceiver,
)
from agent_runtime.adapters.inbound.a2a.shadow_filter import OutwardTaskStoreView
from agent_runtime.adapters.inbound.a2a.unexposed_methods import (
    UnexposedPushConfigHandler,
)
from agent_runtime.adapters.inbound.a2a.wait_windows import WaitWindowedRequestHandler
from agent_runtime.application.serve import ServeOrchestrator
from agent_runtime.bootstrap.config.runtime_config import A2AConfig
from agent_runtime.ports.callback import CallbackBackfiller, ContinuationSource
from agent_runtime.ports.contract import satisfies
from agent_runtime.ports.handler import AgentHandler
from agent_runtime.ports.remote_batch import RemoteBatchRunner
from agent_runtime.ports.session import SessionRequestStore
from agent_runtime.ports.task_admission import ActiveTaskTracker, TaskAdmissionGate


def _observed(store: Any, observer: Optional[Any], tenant_of: Optional[Any] = None) -> Any:
    """给存储视图挂上状态观察者与归属解析；两者都不给时原样返回。

    **包装点在这里，不在宿主那一侧**：宿主换掉 `app.state.task_store` 只是改了
    导出——协议库的处理器在本函数之前就已持有传给它的那个实例。

    观察者用于 FEAT-017 的状态投影（Task 进等待输入或终态时主动发总线投影）。
    归属解析用于同特性的跨租户读核验：协议库的标准查询只按标识取快照、
    不看请求里的租户，那条防线只能落在这一层。

    **两个参数必须一起经这里传**：只传观察者时状态投影正常工作而跨租户核验
    整个透明放行——对外表现是「一切正常」。沿革见台账 NAR-0584。
    """
    if observer is None and tenant_of is None:
        return store
    from agent_runtime.adapters.outbound.bus.task_projector import (  # noqa: PLC0415
        ProjectingTaskStore,
    )

    async def _no_observation(task: Any) -> None:
        """只要归属核验、不要状态投影时的占位观察者。

        包装件的观察者是必填的；给一个空实现比让它可选更清楚——
        可选会让「没传」与「传了个什么都不做的」在类型上无法区分。
        """

    return ProjectingTaskStore(store, observer=observer or _no_observation, tenant_of=tenant_of)


@dataclass(frozen=True)
class InstanceSpec:
    """一个实例的装配输入（§2.3.2「装配内部件的字段」，字段名是契约）。

    由外壳填充：旧入口取形参（`agent_id` 取 `name`、`local_agent_id` 不传），
    托管入口取注册表与配置。
    """

    agent_id: str
    handler: AgentHandler
    #: 影子任务键与批次端口使用的本地标识；`None` 取 `handler.agent_id`
    #: （旧入口），托管填注册 ID。
    local_agent_id: Optional[str] = None
    #: 已解析的静态 Card（`AgentCard`）。名称、描述、版本、技能、模态、流式
    #: 开关、推送声明开关由外壳解出（旧入口由形参与 `a2a_access`，托管由
    #: `HostedCardFactory`）；按请求的地址视图归外壳的路由组装。
    card: Any = None
    #: 该实例的有效远端端点（`merge_remote_endpoints` 的结果，配置类型的
    #: 端点元组；旧入口为空——批次执行器由宿主传入）。
    remote_endpoints: tuple[Any, ...] = ()


@dataclass(frozen=True)
class InstanceComponents:
    """一个实例的私有部件（§2.3.2；每实例一份，§4.3.3 左列）。"""

    task_store: Optional[Any] = None
    #: 批次执行器；没有任何远端端点时为 `None`（沿旧语义，远端委托答「未配置」）。
    batch_runner: Optional[RemoteBatchRunner] = None
    #: 批次执行器的初始化钩子（拉远端卡片填充远端目录），随实例启动序列调用。
    batch_init_hook: Optional[Callable] = None
    #: 批一视图：旧入口外壳自己调批一装配函数的结果；托管外壳按实例从进程级
    #: 装配派生的轻量视图（§4.9）。
    trajectory_view: Optional[Any] = None
    push_config_store: Optional[Any] = None
    push_sender: Optional[Any] = None
    push_callback_cache: Optional[Any] = None
    session_store: Optional[SessionRequestStore] = None
    active_task_query: Optional[ActiveTaskTracker] = None
    task_observer: Optional[Any] = None
    task_tenant_of: Optional[Any] = None
    request_handler_wrapper: Optional[Any] = None
    trajectory_link: Optional[Any] = None
    #: 护栏确认载荷的受理件（Feat-DFX-003b §4.6）：旧入口在组装前由护栏装配建好交入；
    #: `None` 时编排器自建「仅剥除」实例（护栏未启用的部署照旧剥除、不受理）。
    confirmation_handoff: Optional[Any] = None


@dataclass(frozen=True)
class ProcessShared:
    """进程级共享件（§2.3.2；每进程一份，§4.3.3 右列）。外壳建好后只读。"""

    config: Any = None
    readiness: Any = None
    admission: Optional[TaskAdmissionGate] = None
    #: 批一轨迹装配（进程级）。
    trajectory: Optional[Any] = None
    remote_budget: Optional[Any] = None
    remote_http_client: Optional[Any] = None
    security: Optional[Any] = None
    push_http_client: Optional[Any] = None
    webhook_settings: Optional[Any] = None
    task_store_ttl: Optional[Any] = None
    execution_wait_s: float = 300.0
    consume_wait_s: float = 600.0
    max_message_bytes: Optional[int] = None
    push_callback_authorizer: Optional[CallbackAuthorizer] = None


@dataclass(frozen=True)
class HostedInstance:
    """一个实例的全部私有部件（§2.3.2）；装配完成后不再变更。

    `cleanup` 里的同步清理动作按登记逆序执行，每个只捕获普通异常并记类型
    （T34：第 k 个实例装配抛出时，前 k-1 个实例的同步清理动作逆序执行，
    原异常原样传出）。
    """

    agent_id: str
    handler: AgentHandler
    orchestrator: ServeOrchestrator
    executor: A2AAgentExecutor
    #: 协议库请求处理器（未套等待窗口与推送配置收敛）。
    request_handler: DefaultRequestHandler
    #: 受 Part 守卫的分发端点（套了等待窗口、推送配置收敛与宿主包装件，
    #: 建路由用的就是它）。
    guarded_dispatch: Any
    #: 对外视图包装前的原始任务存储（批二装饰后）。
    task_store: Any
    #: 取消登记（在途流登记表）。
    streams: Any
    continuation: Optional[A2ATaskContinuation] = None
    batch_runner: Optional[RemoteBatchRunner] = None
    callback_receiver: Optional[PushCallbackReceiver] = None
    #: 实例级活跃任务跟踪器。
    tracker: Optional[ActiveTaskTracker] = None
    trajectory_link: Optional[Any] = None
    card: Any = None
    cleanup: list[Callable] = field(default_factory=list)
    #: 批次执行器初始化钩（进程级预算接管后由装配挂入，§4.6.1 逐实例启动首步）。
    batch_init_hook: Optional[Callable] = None
    #: 实例停止时撤销其在进程级远端预算里的排队属主（§4.6.1 关停首段、§4.7.2）。
    budget_owner_cancel: Optional[Callable[[], None]] = None
    #: 受 Part 守卫的 JSON-RPC 分发端点（`handle_requests(request)`），装配时
    #: 建一次；托管守卫把请求交给它（§4.4.2）。
    dispatch_endpoint: Any = None


def push_capability_enabled(components: InstanceComponents, shared: ProcessShared) -> bool:
    """卡片能力位与回调接收入口读同一个判定：五项之与加配置开关（§4.3.2）。

    两项（卡片侧声明、接收侧建路由）必须共用这一个判定：拆开各自算一遍时，
    缺判重存储或缺投递件的装配下会出现卡片声明可用而端点回未实现或拒绝，
    权威 `CL-38633e0f13a1` 逐字禁止。旧外壳与托管外壳都调本函数。

    **按契约判，不用 `isinstance`**：`@runtime_checkable` 协议的 `isinstance`
    只查成员**存在**，不看它是不是方法、签名对不对——一个字符串属性就能
    骗过它。沿革见台账 NAR-0585。
    """
    a2a_config = getattr(shared.config, "a2a", None)
    return (
        components.push_config_store is not None
        and components.push_sender is not None
        and satisfies(components.batch_runner, CallbackBackfiller)
        and components.push_callback_cache is not None
        and shared.push_callback_authorizer is not None
        and (a2a_config if a2a_config is not None else A2AConfig()).push_notifications
    )


_logger = logging.getLogger(__name__)


def bind_instance_trajectory(spec: InstanceSpec, components: InstanceComponents) -> None:
    """托管入口按实例接框架轨迹（Feat-Func-037b §4.9）；**只由托管入口调**。

    批一（`components.trajectory_view`）与批二（`components.trajectory_link`）都开时：以本实例的
    审计上报面（`link.audit.record_tool_call`）建一份共享 provider/handler、各持 `tool_observer`
    的轻量视图，交给处理器的 `set_trajectory`；`TurnIndexSpanProcessor` 只向共享 provider 追加
    一次（由 `instance_view` 保证）。**只开批一时交进程级视图本身**，与旧入口
    `create_a2a_app` 只开批一时的行为同形（它也只看批一是否装配）；批一没开即零行为。

    不放在 `assemble_instance` 里：旧入口在组装之前已自己绑过一次，组装里再绑会让单实例
    重复绑定（视图与处理器各两份，处理器拒绝重复绑定时应用起不来）。
    """
    link = components.trajectory_link
    if components.trajectory_view is None:
        return
    view = (
        components.trajectory_view.instance_view(link.audit.record_tool_call)
        if link is not None
        else components.trajectory_view
    )
    setter = getattr(spec.handler, "set_trajectory", None)
    if callable(setter):
        setter(view)
    else:
        _logger.warning(
            "OTel 已装配但 handler 无 set_trajectory 入口（%s）——框架内轨迹不生效",
            type(spec.handler).__name__,
        )


def assemble_instance(
    spec: InstanceSpec,
    components: InstanceComponents,
    shared: ProcessShared,
    budget_owner_cancel: Optional[Callable[[], None]] = None,
) -> HostedInstance:
    """装配一个实例（§4.3.2 左列，从 `create_a2a_app` 闭包原样抽出）。

    输入是已经造好的部件；行为与抽取前逐字相同（零影响判据见模块文档）。
    失败即抛原异常——装配不重试（§4.3.6）。

    形参 budget_owner_cancel：可选的属主撤销回调（§4.7.2）。托管外壳按实例
    传入 `lambda: budget.cancel_owner(inst)`，令本实例停止时该实例的远端排队项
    以取消结算；旧入口不传，行为不变。
    """
    # 编排器只建一次：executor 与 lifespan 必须拿到同一个在途流登记表，
    # 否则关停排水看的是另一张表，等于没接。
    # 同一轮委派与别的中断并存时的失败原因注入上游原文：编排层不写协议名（见该参数的说明）。
    # `local_agent_id`：影子任务键与批次端口使用的本地标识；`None` 时编排器
    # 照旧读 `handler.agent_id`（旧入口零影响，T63）。沿革见台账 NAR-0586。
    # store 只解析一次：所有消费方必须拿到**同一个**实例。**解析提前到建编排器之前**：会话重置的清理件
    # 要持有与批次执行件相同的原始存储（批二装饰在下方 `link` 段，装饰器的 delete 透传，不影响清理）。
    store: Any = components.task_store if components.task_store is not None else InMemoryTaskStore()
    # 会话重置清理件（照上游 `A2AEnabledServeOrchestrator.resetConversation`）：持原始存储、不持对外视图
    # （对外视图删影子 Task 会抛）；调用上下文由 `reset_conversation(call_context=...)` 逐次传入，这里给的只是
    # 不传时的默认值（未认证形态）——开了认证的宿主要传请求链路的上下文（协议库存储按属主分区）。
    # 本地身份**按编排器的解析规则取**（显式值优先，否则读处理器身份；影子任务键用的就是它），闭包延迟到
    # 清理时解析——另写一条取值规则会让清理件查的影子键与建影子时的键对不上（全量检视 2026-10-30 实测空身份时影子残留）。
    conversation_cleanup = TaskStoreConversationCleanup(
        store,
        local_agent_id=lambda: orchestrator.local_agent_id,
        call_context=system_call_context,
    )
    orchestrator = ServeOrchestrator(
        spec.handler,
        batch_runner=components.batch_runner,
        mixed_interrupts_error=MIXED_DELEGATION_INTERRUPTS,
        local_agent_id=spec.local_agent_id,
        confirmation_handoff=components.confirmation_handoff,
        conversation_cleanup=conversation_cleanup,
    )
    # 批二不挂 `reset_conversation` 自动清理（DRB 裁定，与 Java 批二 §3.3 同一裁定）：
    # 一律依赖 TTL 惰性清理。理由三条——version-scope 无此要求；审计快照/决策是
    # append-only 证据，主动销毁在合规上说不通；挂点收益（提前释放若干 TTL 内 key）
    # 不抵误删风险。
    # `TrajectoryStore.clear_conversation` 手动清理能力保留，供运维侧显式调用。
    # 回调回灌的落点（Feat-Func-004b §3.4.1）：接收入口经本方法把载荷交进来，
    # 编排层再委托批次执行器认领。未注入批次执行器时不接——接一个恒返回假的
    # 方法，会让「装配缺失」看起来像「认领不到」，两者的排查方向完全不同。
    # 沿革见台账 NAR-0587。
    if satisfies(components.batch_runner, CallbackBackfiller):
        # **用类型收窄代替布尔标志**：`satisfies` 的布尔投影推不出「那个对象非空且
        # 满足回灌端口」。判定已在上一行完成，此处只做静态收窄、不重做判定
        # （`satisfies` 为何不返回 `TypeGuard`，见 `ports/contract.py`）。
        backfiller = cast(CallbackBackfiller, components.batch_runner)

        async def _accept_push_callback(task_id: str, body: Any) -> bool:
            return await backfiller.claim_callback(task_id, body)

        # 实例赋值遮蔽同名类方法：签名已对齐（都返回本次是否真回灌），
        # 剩下的只是「不能给方法赋值」这一条形态约束，就地标注。
        orchestrator.accept_push_callback = _accept_push_callback  # type: ignore[method-assign,assignment]
        # **能力标志与方法一起接**：接收器据它对外报告是否真的回灌了。
        # 只接方法不接标志，会让真接上的部署对外恒报「未回灌」，投递方无谓重试。
        orchestrator.can_backfill_callback = True  # type: ignore[attr-defined]

    link = components.trajectory_link
    # 会话上下文写侧（Feat-Func-004b §2.3.1.1）：未注入存储件即不写。
    # `agent_id` 取实例身份——旧入口即 `name`（存量写该键时同样取本进程的服务
    # 身份），托管取注册 ID。
    # 批二：轮次预置的读面。**闭包延迟取值**——`store` 在下方批二装配段
    # 才被换成装饰实例，闭包在请求期解析、拿到的必是装饰后的那个
    # （直接在这里取 `store.current_round` 拿到的是未装饰存储）。
    # 抽取保持同一作用域：`store` 与执行器同在 `assemble_instance` 的帧里，
    # 前向引用语义与抽取前逐字相同（§4.3.2 闭包内顺序）。
    executor = A2AAgentExecutor(
        orchestrator,
        session_store=components.session_store,
        agent_id=spec.agent_id,
        # 闭包延迟取值（见上方说明）：`store` 在下方批二装配段才被换成装饰实例，闭包在请求期
        # 解析、拿到的是装饰后的那个。
        round_lookup=(
            (lambda tid: store.current_round(tid)) if link is not None else None
        ),
    )

    if link is not None:
        # 先装饰，再双喂——本装饰器行为全透传，不在 remote_wiring 的
        # 「拒收对外视图」守卫（`remote_wiring.py` 的 `build_remote_batch_runner`，针对
        # OutwardTaskStoreView 的过滤行为）的拒绝语义内。
        store = link.decorate_task_store(store)
        if components.batch_runner is not None:
            # 早建的批次执行器持有的是未装饰存储——经公开入口替换为同一装饰实例，
            # 否则影子 save 绕行（见上方装配顺序约束）。
            # 这两个成员在端口 `RemoteBatchRunner` 上未声明（具体件 `remote_wiring`
            # 的实现才有）；抽取前同形调用在未标注函数体内、静态检查不可见，
            # 随本函数标注而显形——就地标注，不改端口（端口面由 FEAT-037b §4.7 另行处置）。
            components.batch_runner.replace_task_store(store)  # type: ignore[attr-defined]
            # M2：传播路径同型对齐——宿主走「工厂按配置自动装配 link」路径时，
            # link 在本工厂内才存在，remote wiring 早已完成，副索引从未挂上
            # （parent_run_id 报文体改写与批二 hook 静默缺失）。
            # 与 replace_task_store 同一形态：对早建的成员调用器补挂。
            #
            # **hook 侧的宿主义务**：批二出站 hook 挂在注入的 httpx_client 上
            # （`build_remote_coordinator(trajectory_link=...)`），本工厂够不到
            # 那个客户端——**要同时开 trajectory.link 与远端委派的宿主，
            # 应自行 `maybe_assemble_link(...)` 预建 link，同时喂给
            # `build_remote_coordinator` / `build_remote_batch_runner` 与本工厂**
            # （与批一 trajectory 的双入口共用同一形态）；否则出站只有底座
            # 通用 traceparent 钩子兜底，parent_run_id 精确父挂接缺失。
            caller = components.batch_runner.member_caller  # type: ignore[attr-defined]
            if caller is not None and not caller.propagation_index_attached:
                caller.set_propagation_index(link.index)

                async def _parent_run_lookup(parent_task_id: str) -> str:
                    round_seq = await link.store.get_round(parent_task_id)
                    return f"{parent_task_id}#{round_seq or 1}"

                caller.set_parent_run_lookup(_parent_run_lookup)
    # 对外视图拒绝影子任务（总体设计 §5 对外兼容锁第 3 条）。
    # **只包给协议库的请求处理器**——内部批次协调与级联清理必须读到影子任务，
    # 它们持有的是未包装的 `store`。JSON-RPC 分发全在协议库内部，入站适配器里
    # 没有拦截点，故隔离只能落在存储视图这一层。
    request_handler = DefaultRequestHandler(
        agent_executor=executor,
        # 视图按结构满足存储契约但**不继承**协议库基类：§13 已登记继承 SDK 内部结构
        # 是既知风险。静态检查只认名义类型，故就地标注——理由写在这里，
        # 不是因为「改不动」，是因为继承本身是被登记过的风险。
        # **不传队列管理器**：协议库 `DefaultRequestHandlerV2` 的这个参数
        # 逐字标着「Kept for backward compat in signature」，整个类体零使用。
        # V2 的事件队列由 `agent_execution/active_task.py` 的 `EventQueueSource()`
        # 建，容量固定 1024，`ActiveTask.__init__` 连容量参数都不接受。
        # 传进去的任何队列管理器都不会被调用一次——见 §13 的 H-SERVE-7 登记。
        task_store=_observed(  # type: ignore[arg-type]
            OutwardTaskStoreView(store), components.task_observer, components.task_tenant_of
        ),
        agent_card=spec.card,
        push_config_store=components.push_config_store,
        push_sender=components.push_sender,
    )
    # **推送回调触发的自动续跑**（待修清单 N62）：回调把批次最后一个成员落定时，经本续跑入口重入父任务、
    # 以批次结果恢复本地智能体（照上游 `A2ATaskContinuation`，装配在协调器的 `continuation` 上）。
    # 它要重入任务的事件管线，只有这里拿得到协议库的请求处理器；读父任务状态用未包对外视图的原始存储。
    # 调用上下文取默认未认证形态：协议库 TaskStore.get 按上下文解析属主分区，
    # system_call_context 解析到空串属主——未开认证时所有 Task 都在空串分区，读得到；
    # 开了认证、按属主分区存任务的宿主读不到父任务、自动续跑不发生，须自行装配续跑入口。
    # Java 的 taskStore.get(taskId) 不按属主过滤，这是 Python SDK 的结构性差异（待办）。
    continuation: Optional[A2ATaskContinuation] = None
    if satisfies(components.batch_runner, ContinuationSource):
        source = cast(ContinuationSource, components.batch_runner)
        # RemoteBatchRunner 初始化 _continuation = None，attach_continuation 赋值；
        # 此检查仅对 RemoteBatchRunner 生效——其他 ContinuationSource 实现没有
        # _continuation 属性，getattr 恒返 None，已挂接的续跑入口会被覆盖。协议无 getter，待补。
        if getattr(source, "_continuation", None) is None:
            continuation = A2ATaskContinuation(
                request_handler,
                store,
                system_call_context,
                admission=shared.admission,
                active_task_query=components.active_task_query,
            )
            source.attach_continuation(continuation.submit)
    # 两个等待窗口（Feat-Func-001b §6.2）：协议库无整体上限，长执行会把连接一直挂住。
    # **组合包装、不继承**——§13 已登记「以继承方式耦合 SDK 内部结构」是既知风险。
    # **另起变量名**：复用 `request_handler` 会让静态检查把类型锁在协议库的处理器上，
    # 包装件赋回去即报不兼容——那是变量复用的假象，不是包装形态的问题。
    windowed_handler = WaitWindowedRequestHandler(
        request_handler,
        execution_wait_s=shared.execution_wait_s,
        consume_wait_s=shared.consume_wait_s,
    )
    # 用包装后的处理器：两个等待窗口靠它生效。用未包装的那个等于窗口失效，
    # 而失效是静默的——长执行把连接一直挂住，看起来只是「慢」。
    # 包装件按结构满足协议库的处理器契约但不继承它，理由同上面的存储视图：
    # §13 已登记继承 SDK 内部结构是既知风险。
    #
    # 回调配置管理方法当前版本不暴露（`CL-735bb6426888`、`:70`、`:111` 三处 MUST）。
    # 拦在处理器层：不关掉能力位、不弃注入存储，因为那两条都会连带打断内联配置这条
    # MUST 路径（`CL-fd6ac5dbbeba`）；也不拦在路由层。错误码按方法分别返回、不统一——
    # 两者都是详设 `Feat-Func-001b` §2.3.4 依存量定的，理由是对外兼容。内联配置走另一段
    # 共用逻辑，不经这几个方法，故不受影响。理由详见该模块文档。沿革见台账 NAR-0588。
    exposed_handler = UnexposedPushConfigHandler(windowed_handler)
    # **宿主的包装件套在最外层，且在建路由之前**：路由绑定的就是这个结果，
    # 故它对外真实生效。放在建路由之后等于没套——那正是本仓已实证的陷阱形态
    # （宿主换 `app.state` 只改导出，执行链路上的那个没变）。
    if components.request_handler_wrapper is not None:
        exposed_handler = components.request_handler_wrapper(exposed_handler)

    # 回调接收入口（Feat-Func-001b §3.1）：接收器在这里建，路由在外壳建。
    # 判定源是能力门本身（五项之与加配置开关，`push_capability_enabled`），
    # 不是它的某一项：按某一项判定再 `assert` 断言另一项非空会在装配期崩溃，且
    # `python -O` 下 `assert` 整条移除，理由见外壳路由段 `_build_push_callback_route`
    # 的说明。判重存储的非空判定保留在条件里而非
    # 依赖蕴含：它虽是能力门的第五项、逻辑上冗余，但静态检查推不出这层蕴含，
    # 写出来才能让类型收窄，且将来能力门增删项时这里不会静默失效。沿革见台账 NAR-0589。
    callback_receiver: Optional[PushCallbackReceiver] = None
    if push_capability_enabled(components, shared):
        cache = components.push_callback_cache
        if cache is not None:
            callback_receiver = PushCallbackReceiver(
                orchestrator,
                cache,
                authorizer=shared.push_callback_authorizer,
                # 批二（X3）：安全决策上报面——回调鉴权三判（未配置/未通过/通过）
                # 进审计五类决策的 security 一类。
                security_observer=(
                    link.audit.record_security_decision if link is not None else None
                ),
            )

    return HostedInstance(
        agent_id=spec.agent_id,
        handler=spec.handler,
        orchestrator=orchestrator,
        executor=executor,
        request_handler=request_handler,
        guarded_dispatch=exposed_handler,
        # 托管入口的分发端点带租约上下文构造件（Feat-DFX-002b §4.5）：守卫放进请求作用域的
        # 租约经它交给执行器，额度在任务执行结束时归还。条件与旧入口路由同一条。
        dispatch_endpoint=guarded_jsonrpc_routes(
            exposed_handler,
            rpc_url="/",
            context_builder=(
                LeaseCarryingContextBuilder()
                if shared.admission is not None or components.active_task_query is not None
                else None
            ),
        )[0].endpoint,
        task_store=store,
        streams=orchestrator.active_streams,
        continuation=continuation,
        batch_runner=components.batch_runner,
        callback_receiver=callback_receiver,
        tracker=components.active_task_query,
        trajectory_link=link,
        card=spec.card,
        cleanup=[],
        batch_init_hook=components.batch_init_hook,
        budget_owner_cancel=budget_owner_cancel,
    )


def build_instance_components(
    spec: InstanceSpec,
    shared: ProcessShared,
    scoped_cache: Optional[Any],
) -> InstanceComponents:
    """新写的实例部件构造（§4.3.2，仅托管入口，每实例一次）。

    把今天由参考宿主私有函数构造的部件搬进 SDK 按实例构造：任务存储、会话请求
    快照存储、推送配置存储与投递件、回调判重缓存、活跃任务跟踪器、批次执行器、
    批二链路。`scoped_cache` 是作用域客户端（实例私有）；`None` 时任务存储退回
    内存、其余共享存储件缺席（开发与测试）。

    进程级共享件（准入闸、预算、批一轨迹装配、HTTP 客户端、就绪视图）从 `shared`
    取，不在此重造；每实例私有的吃作用域客户端（§4.3.3 左列）。
    """
    # —— 任务存储：内存或 RedisTaskStore(作用域客户端) ——
    if scoped_cache is not None:
        from agent_runtime.adapters.inbound.a2a.task_store import (  # noqa: PLC0415
            RedisTaskStore,
        )

        task_store = RedisTaskStore(scoped_cache, ttl=shared.task_store_ttl)
    else:
        task_store = InMemoryTaskStore()

    # —— 会话请求快照存储（每实例，作用域客户端）——
    session_store: Optional[SessionRequestStore] = None
    if scoped_cache is not None:
        from agent_runtime.adapters.outbound.session.shared_keys import (  # noqa: PLC0415
            SharedSessionStore,
        )

        session_store = SharedSessionStore(scoped_cache)

    # —— 推送配置存储与投递件、回调判重缓存（每实例，作用域客户端）——
    push_config_store = None
    push_sender = None
    push_callback_cache = None
    # 推送投递件要 HTTP 客户端与投递设置两样，**任一为空则不装配推送能力**（§4.3.2；C09）。
    if (
        scoped_cache is not None
        and shared.push_http_client is not None
        and shared.webhook_settings is not None
    ):
        from agent_runtime.adapters.inbound.a2a.webhook import (  # noqa: PLC0415
            RedisPushNotificationConfigStore,
            TrustedWebhookSender,
        )

        settings = shared.webhook_settings
        # 推送配置与 Task 同源同值：两侧共用同一个存活期对象（§4.3.2；C10）。
        push_config_store = RedisPushNotificationConfigStore(
            scoped_cache, settings=settings, ttl=shared.task_store_ttl
        )
        push_sender = TrustedWebhookSender(
            shared.push_http_client, push_config_store, settings=settings
        )
        # 回调判重缓存就是作用域客户端本身（`create_a2a_app` 对它的既有语义）。
        push_callback_cache = scoped_cache

    # —— 活跃任务跟踪器（每实例；§4.7.3：必须以 admission=None 构造，聚合件自行读闸）——
    active_task_query = None
    if scoped_cache is not None:
        concurrency = getattr(shared.config, "concurrency", None) if shared.config else None
        if concurrency is not None and hasattr(concurrency, "max_concurrent_tasks"):
            from agent_runtime.adapters.outbound.concurrency.task_quota import (  # noqa: PLC0415
                RedisTaskQuotaTracker,
            )

            active_task_query = RedisTaskQuotaTracker(
                scoped_cache,
                max_concurrent_tasks=concurrency.max_concurrent_tasks,
                admission=None,
            )

    # —— 批二链路（每实例；存储吃作用域客户端，identity_lookup 读本实例会话快照）——
    trajectory_link = None
    if scoped_cache is not None and shared.config is not None:
        from agent_runtime.bootstrap.trajectory import (  # noqa: PLC0415
            maybe_assemble_link,
        )

        trajectory_link = maybe_assemble_link(
            shared.config, redis=scoped_cache, session_store=session_store
        )

    # —— 批次执行器（每实例；端点用全局+局部合并结果）——
    batch_runner = None
    batch_init_hook = None
    if spec.remote_endpoints:
        from a2a.types.a2a_pb2 import Task  # noqa: PLC0415

        from agent_runtime.bootstrap.remote_wiring import (  # noqa: PLC0415
            build_remote_batch_runner_with_init,
        )

        batch_runner, batch_init_hook = build_remote_batch_runner_with_init(
            shared.config,
            httpx_client=shared.remote_http_client,
            task_store=task_store,
            task_factory=Task,
            session_store=session_store,
            handler=spec.handler,
            endpoints=spec.remote_endpoints,
            remote_budget=shared.remote_budget,
            budget_owner=spec.agent_id,
            # 出站安全件进程共享（Feat-Func-037b §2.3 承接 Feat-Func-043b）：各实例的远端协调件
            # 以同一个 `security` 为受保护目标各建专属客户端。
            security=shared.security,
            # 两批轨迹（C14）：dispatch span 与跨进程 parent_run_id 传播靠它们，
            # 与旧入口把 `_trajectory`、`_link` 交给批次执行器同形。
            trajectory=shared.trajectory,
            trajectory_link=trajectory_link,
        )

    return InstanceComponents(
        task_store=task_store,
        batch_runner=batch_runner,
        batch_init_hook=batch_init_hook,
        trajectory_view=shared.trajectory,
        push_config_store=push_config_store,
        push_sender=push_sender,
        push_callback_cache=push_callback_cache,
        session_store=session_store,
        active_task_query=active_task_query,
        task_observer=None,
        task_tenant_of=None,
        request_handler_wrapper=None,
        trajectory_link=trajectory_link,
    )


__all__ = [
    "HostedInstance",
    "InstanceComponents",
    "InstanceSpec",
    "ProcessShared",
    "assemble_instance",
    "build_instance_components",
    "push_capability_enabled",
]
