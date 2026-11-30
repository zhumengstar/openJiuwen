# coding: utf-8
# 超长行全在注释与文档串：权威路径必须连写才可复制跳转，Markdown 表格断行即损坏。
# 对齐上游 checkstyle 对 Javadoc 续行的同类排除；代码行宽由 ruff formatter 保证。
# pylint: disable=line-too-long


"""composition root：装配远端调用控制面（FEAT-004 §2/§5.1.3）。

把 a2a-sdk 的真实 Client 构造 + Card 拉取 + 目录 + 编排收敛于最外层：按配置端点用
RemoteCardResolver 拉 Card 刷新目录、用 a2a-sdk ClientFactory 建真实 Client 包成
RemoteAgentClient，产出 RemoteCallCoordinator 供上层远端工具消费。

a2a-sdk / httpx 的构造被隔离在本装配点（洋葱最外层）——coordinator/client/directory 皆经注入，
不自 import a2a-sdk。启动期拉不到 Card 的端点在目录中降级（不冒充可用，§5 红线）。
"""

from __future__ import annotations

import dataclasses
import logging
from typing import Any, Optional, Sequence

from agent_runtime.adapters.inbound.a2a.shadow_filter import OutwardTaskStoreView
from agent_runtime.adapters.outbound.remote.batch_runner import RemoteBatchExecutor
from agent_runtime.adapters.outbound.remote.card_resolver import RemoteCardResolver
from agent_runtime.adapters.outbound.remote.client import RemoteAgentClient
from agent_runtime.adapters.outbound.remote.config import RemoteAgentConfig
from agent_runtime.adapters.outbound.remote.coordinator import RemoteCallCoordinator
from agent_runtime.adapters.outbound.remote.directory import RemoteAgentDirectory
from agent_runtime.adapters.outbound.remote.member_caller import RemoteMemberCaller
from agent_runtime.bootstrap.contract_check import ContractViolation, require
from agent_runtime.bootstrap.errors import ConfigError
from agent_runtime.ports.remote import RemoteAgentCaller, RemoteAgentCardResolver
from agent_runtime.ports.session import SessionRequestStore

_logger = logging.getLogger(__name__)


def _check_outbound_security_config(security: Any, endpoints: Any, session_headers_value: str) -> None:
    """同步装配阶段的安全配置检查（Feat-Func-043b §6.3②）。

    在 `build_remote_coordinator` 的函数顶部、`build_remote_batch_runner_with_init`
    在端点确认存在后（无端点时返回 (None, None) 早退、执行器不建、模式无消费方，
    故不查；协调件无端点仍建空目录的协调件，故照查）调用，把本体异常翻译成
    装配层 ``ConfigError``（``raise ... from``，因果不断）：

    - ``validate_endpoints``：E22（端点启用目标 TLS 而 security 为 None）、
      E01–E05（``resolve_tls_material`` 的纯函数检查）、E23（被接管端点与其他
      端点发现基址重复）；
    - 会话请求头模式（E17）：``session-headers`` 取值与 ``legacy-full`` 是否已
      登记的检查（§6.3②：也在装配函数里），消息带 ``a2a.remote-invocation.
      session-headers`` 属性路径。

    这一档的错误在构建应用时同步抛出，**不受 ``init_fail_fast`` 影响**，应用起不来。
    未传 security 且无端点启用目标 TLS、模式缺省时，行为与引入前一致（不抛）。
    """
    from agent_runtime.adapters.outbound.remote.session_headers import (  # noqa: PLC0415
        SessionHeaderModeConfigError,
        filter_session_headers,
    )
    from agent_runtime.adapters.outbound.security.tls_material import (  # noqa: PLC0415
        TlsConfigError,
        validate_endpoints,
    )

    try:
        validate_endpoints(security, endpoints)
        filter_session_headers({}, str(session_headers_value or "sensitive-excluded"))
    except TlsConfigError as exc:
        raise ConfigError(f"远端装配安全配置检查失败：{exc}") from exc
    except SessionHeaderModeConfigError as exc:
        raise ConfigError(f"a2a.remote-invocation.session-headers：{exc}") from exc


async def build_remote_coordinator(
    config: RemoteAgentConfig,
    *,
    httpx_client: Any,
    #: 配置段 `a2a.remote_invocation`。给了它就用它的取消传播开关——但**显式取值优先**：
    #: `config.cancel_on_failure` 显式给了（不是 None）就以 `config` 为准。
    remote_invocation: Any = None,
    trajectory: Any = None,
    trajectory_link: Any = None,
    directory: Optional[RemoteAgentDirectory] = None,
    security: Any = None,
) -> tuple[RemoteCallCoordinator, RemoteAgentDirectory]:
    """装配远端调用控制面：拉 Card 刷新目录 + 建真实 a2a Client → RemoteCallCoordinator。

    httpx_client 由调用方注入（生命周期归调用方）。返回 (coordinator, directory)——directory
    暴露以便运行期再刷新/降级。端点不可达 → 目录降级（该 agent_id 后续调用得 REMOTE_UNAVAILABLE）。

    **取消传播开关有两个承载处**：宿主直接构造的 `RemoteAgentConfig`（显式给值时优先），
    与配置文件里的 `a2a.remote_invocation` 段（配置文档 §2.8b，前者未给时取它）。
    两处都要读，否则宿主照文档写的配置不生效（G-03 那类「配置模型里有而没有装配路径去读」）。

    参数 trajectory：轨迹装配件（DFX-001 批一）。给了就在产出 coordinator 后、
    交出去之前给 `call` 包上 `sub_agent.dispatch` span 装饰（行为全透传）——
    本函数是 runtime 侧唯一持有该实例、且保证在 member_caller 拿到它之前的装配点。

    参数 trajectory_link：批二装配件（DFX-001 全链路与审计）。给了就再挂一个
    按传播副索引直查的 hook 写 traceparent，并把副索引的取数方法交给远端客户端工厂：
    客户端在构造请求时把 `parent_run_id` 写进消息 metadata（X9，跨进程执行树挂父），
    hook 不改已造好的报文体。

    参数 directory：要填充的远端目录。**给了就填它、不另建**——远端代理工具的安装件
    在同步装配期就要拿到目录（见 `build_remote_batch_runner_with_init`），
    而卡片要到这里才拉得到；两处不是同一个目录，安装件读到的就永远是空的。

    参数 security：出站安全件（Feat-Func-043b，`OutboundSecurity`）。不传时行为与该特性引入前
    一致；有端点启用目标 TLS 而未传 → 同步拒跑（`tls_config/security_missing`，
    E22，不静默按未配置处理）。同步装配阶段的安全配置检查在函数顶部
    （`_check_outbound_security_config`：E17/E22/E23 与 E01–E05）。沿革见台账 NAR-0611。
    """
    _check_outbound_security_config(
        security,
        config.endpoints,
        getattr(remote_invocation, "session_headers", "sensitive-excluded"),
    )
    from a2a.client import ClientConfig, ClientFactory  # a2a-sdk 绑定隔离在本装配点

    from agent_runtime.adapters.outbound.remote.jsonrpc_transport import (  # noqa: PLC0415
        register_result_data_transport,
    )
    from agent_runtime.adapters.outbound.remote.trace_headers import (  # noqa: PLC0415
        install_traceparent_header,
    )

    # **出站带 W3C 链路头**：与南向报文里那一条是两条载体，两条都要（见该模块说明）。
    # 挂在注入进来的客户端上，逐请求求值——设成默认头会让同一客户端上所有请求
    # 都带第一次那个值，下游据此把互不相关的调用挂进同一棵链路树。
    # 本钩子取环境当前链路（宿主自装 OTel 也生效），是**通用载体**；下方批二钩子
    # 在副索引命中时覆写同名头（值相同——两者都取当前 span 上下文）。报文体里的 parent_run_id
    # 不在钩子里改：由下面的客户端工厂在构造请求时写进消息元数据。
    install_traceparent_header(httpx_client)

    if trajectory_link is not None:
        from agent_runtime.adapters.outbound.trajectory.propagation import (  # noqa: PLC0415
            attach_traceparent,
        )

        httpx_client = attach_traceparent(httpx_client, trajectory_link.index)

    configured_cancel = (
        getattr(remote_invocation, "cancel_on_failure", None)
        if remote_invocation is not None
        else None
    )
    if config.cancel_on_failure is None and configured_cancel is not None:
        # 判定按「有没有显式给」，不按「是不是默认值」：以默认值为界时，宿主显式写成
        # 默认值（开）会被配置段的「关」静默盖掉。未显式给时字段是 None，取配置段的值；
        # 配置段没有这一项或为空值时同样算未配置（与 `build_remote_batch_runner` 一致，待修清单 N114），
        # 保持 None，由协调件配置的生效默认值兜底。
        config = dataclasses.replace(config, cancel_on_failure=bool(configured_cancel))

    def _make_factory(client: Any) -> tuple:
        """给定 httpx 客户端造同样装配（流式、结果数据传输注册）的协议库工厂，
        连同它所用的 ``ClientConfig`` 一起返回（Feat-Func-043b §4.3.1：装配层
        公开构造，不读协议库工厂的私有 ``_config``）。
        """
        cfg = ClientConfig(httpx_client=client, streaming=True)
        f = ClientFactory(cfg)
        register_result_data_transport(f, client)
        return f, cfg

    factory, client_config = _make_factory(httpx_client)
    # 按端口标注：装配处构造具体实现，用的是端口契约（依赖倒置）。
    resolver: RemoteAgentCardResolver = RemoteCardResolver(httpx_client)
    directory = directory if directory is not None else RemoteAgentDirectory()
    # 存的是**底层客户端**（连接），按端点复用；包装件按调用建（见下方工厂的理由）。
    clients: dict[str, Any] = {}

    # Feat-Func-043b：被接管端点（启用目标 TLS 或注入认证扩展）登记受保护目标——
    # 启动初始化钩子里同步做（带 TLS：材料合并→安全上下文 E06–E08/E20/E21→
    # 专属客户端；仅认证扩展：沿用共享客户端与工厂）；未被接管返回 None，
    # 完全沿现有路径。
    secured_by_agent: dict[str, Any] = {}
    if security is not None:
        for ep in config.endpoints:
            secured_by_agent[ep.agent_id] = security.register_target(
                target_id=ep.agent_id,
                url=ep.url,
                tls=ep.tls,
                shared_client=httpx_client,
                shared_factory=factory,
                shared_config=client_config,
                make_factory=_make_factory,
            )

    for ep in config.endpoints:
        card = await resolver.fetch(ep.url)
        if card is None:
            directory.mark_unavailable(ep.agent_id)  # 不可达 → 降级，不冒充可用
            continue
        # Card 描述一并记入：技能都没有描述时，代理工具的描述回落到它（`tools._describe`）。
        directory.mark_available(
            ep.agent_id, ep.url, card["skills"], description=card.get("description") or ""
        )
        secured = secured_by_agent.get(ep.agent_id)
        if secured is not None:
            # Feat-Func-043b：Card 发现沿共享客户端（判断 12）；目标 TLS 只作用于
            # 调用——经专属客户端的协议库工厂建代理（启动期选实际地址＋E24）。
            proto_card = await secured.fetch_card()
            if proto_card is None:
                directory.mark_unavailable(ep.agent_id)
                continue
            clients[ep.url] = secured.client(proto_card)
        else:
            clients[ep.url] = await factory.create_from_url(ep.url)

    #: 出站消息元数据（parent_run_id）取自批二的传播副索引；没装批二即不带。
    message_metadata_for = trajectory_link.index.message_metadata_for if trajectory_link is not None else None

    def client_factory(url: str, *, event_rail: Any = None) -> RemoteAgentClient:
        """每次调用建一个**新的包装件**，底层连接仍复用。

        **不能复用包装件**：它把远端任务标识存成自己的实例字段，而同一端点的多个
        并发调用会共用它——后发起的覆盖先发起的，成员随即被登记上别人的远端标识，
        回调认领因此认错成员。

        包装件本身只持有底层客户端的引用，建它的代价可忽略；真正贵的是底层连接，
        那一份仍按端点复用（`clients` 里存的就是它）。

        参数 event_rail：本次调用的 FEAT-027 事件投射轨，由成员调用件按委派建后经
        调用编排件传下来。**同样不能装配期建一份共用**——轨持有判重与终态保护状态，
        共用会让上一次调用的终态把这一次的事件全挡掉。传 None 时本件行为与
        该特性引入前逐帧一致。沿革见台账 NAR-0612。
        """
        return RemoteAgentClient(clients[url], event_rail=event_rail, message_metadata_for=message_metadata_for)

    coordinator = RemoteCallCoordinator(config, directory, client_factory)
    if trajectory is not None:
        from agent_runtime.adapters.outbound.trajectory.egress import (  # noqa: PLC0415
            wrap_remote_call,
        )

        # 包装后回填到实例位：协调件是本函数刚造的，改它不影响别的实例。
        coordinator.call = wrap_remote_call(trajectory.tracer, directory)(coordinator.call)
    return coordinator, directory


def _make_fetch_task_payload(coordinator: Any) -> Any:
    """造回查回调：用协调件的 get_task_payload 取完整回调载荷（详设 §4.3）。"""
    async def _fetch(agent_id: str, task_id: str) -> Optional[dict]:
        return await coordinator.get_task_payload(agent_id, task_id)
    return _fetch


def build_remote_batch_runner(
    coordinator: Any,
    *,
    task_store: Any,
    call_context: Any = None,
    task_factory: Any,
    #: 以下四项**默认 None 表示未显式传**：未传时取配置段的同名项，配置段也没给时
    #: 取执行器的构造默认值（本函数不另写一份默认值，见函数体的解析处）。
    #:
    #: 并发预算。未传且无配置段时为执行器默认 **16**（`DEFAULT_CONCURRENCY`），照 Java 取上游
    #: `maxConcurrency = 16`（待修清单 B29）；存量 v0.1.1 是 3，保留办法见
    #: `upgrade/UPGRADE-GUIDE.md`。
    #: 执行器上所有批次共享同一份槽与队列；显式传或配置段给出小于等于 0 的值均拒收。
    #: 沿革见台账 NAR-0613。
    concurrency: Optional[int] = None,
    #: 等待队列上限。未传且无配置段时为 **256**（执行器的 `DEFAULT_QUEUE_LIMIT`），取上游
    #: `A2AProperties.RemoteInvocationProperties` 的 `maxQueueSize = 256`
    #: （权威属性 `openjiuwen.service.a2a.remote-invocation.max-queue-size`；问题台账 P2-04b）。
    #:
    #: 默认须排队：不排队时超出并发预算的委托直接不发起，不满足权威 `CL-c243bd034a8f`
    #: 「并发预算不足时，runtime 可以排队部分调用，但不得丢弃委托或静默改写结果」。
    #: 沿革见台账 NAR-0614。
    queue_limit: Optional[int] = None,
    #: 排队等待超时秒数。未传且无配置段时为 **30**（执行器的 `DEFAULT_QUEUE_TIMEOUT_S`），取上游同一处的 `queueTimeoutSeconds = 30L`
    #: （权威属性 `openjiuwen.service.a2a.remote-invocation.queue-timeout-seconds`）。
    #: 入队后这么久还没轮到发起，该成员判失败、类别 `REMOTE_OVERLOADED`。
    queue_timeout_s: Optional[float] = None,
    #: 调用深度上限。未传且无配置段时为执行器默认 3，对齐存量（§6.3.1）。
    max_call_depth: Optional[int] = None,
    #: 批二装配件（DFX-001 全链路与审计）。给了就把成员调用器的传播副索引挂上——
    #: 派发时它把成员 contextId 登记进索引，出站 hook 据此注入 traceparent 与
    #: parent_run_id。
    trajectory_link: Any = None,
    #: 共享会话缓存的读取件。**不注入即不发南向数据片段**——存量的凭据透传
    #: 走 `session_context.headers`，读不到会话时南向恒回落单文本片段（G-01）。
    #: 两个应用工厂都收 `session_store`，宿主把同一份传进来即可。沿革见台账 NAR-0615。
    session_store: Optional[SessionRequestStore] = None,
    #: 配置段 `a2a.remote_invocation`（对齐上游属性路径）。给了它就以它为准取三上限
    #: 与排队超时——但**显式形参优先**：宿主逐项传参（含显式传默认值）的既有装配
    #: 不因读配置而静默改变。
    remote_invocation: Optional[Any] = None,
    #: 进程级共享远端委派预算（Feat-Func-037b §4.7.2）。托管时全实例共用一份，
    #: 并发许可、在途计数、队列上限、排队超时四项经它；不传时本执行器沿用私有
    #: 槽与计数（旧入口零影响）。
    remote_budget: Optional[Any] = None,
    #: 本实例的属主标识（共享预算按它登记等待者、实例停止时只撤它自己的排队项）。
    budget_owner: Any = None,
) -> RemoteBatchExecutor:
    """装配批次执行器与单成员调用器（Feat-Func-004b §3.4.1）。

    参数 task_store：**必须是未经对外视图包装的原始存储**（§3.4.4）。
        对外视图按标识前缀拒绝一切影子任务读取，而批次快照正以影子任务为载体——
        包成视图后一条快照也读不到：批次标识无法跨轮保持、异步回调无法认领，
        而两者都不报错，只表现为续接失败与回调丢失。
    参数 task_factory：产一个空任务对象的工厂，供首次建立影子任务时使用。

    参数 call_context：后台操作使用的调用上下文，默认未认证形态。**开了认证的宿主须给**
        ——协议库的存储按上下文解析出的属主分区，不一致时后台操作看不到请求链路写入的任务。

    **两件互相引用，故分两步构造**：调用器要在拿到远端任务标识时通知执行器登记成员，
    而执行器要拿调用器去执行成员。先建执行器（调用器位暂空），再建调用器并回填——
    这是本装配点唯一一处两阶段构造，写在一处以免它散到别处后无人看得出为什么。
    """
    # 装配期契约校验：宿主可以传任何东西进来，放行会把故障推迟到委派发出时。
    require(coordinator, RemoteAgentCaller, param="coordinator")
    # 拒收对外视图：文档明写此处要未经包装的原始存储（§3.4.4）——批次协调与
    # 级联清理必须读得到影子任务，而对外视图正是用来拒绝它们的。
    # 传错时的现象是「读影子抛不支持 → 被吞 → 认领恒假」，对外无任何错误信号；
    # 装配期拒收把它变成一个当场可见的失败。沿革见台账 NAR-0616。
    if isinstance(task_store, OutwardTaskStoreView):
        raise ContractViolation(
            "参数 `task_store` 传入了对外视图。批次协调需要读影子任务，"
            "而对外视图的职责正是拒绝它们——传它进来会让回调认领恒假且无任何信号。"
            "此处要未经包装的原始存储。"
        )

    # 显式优先的判定按「有没有传」（None 即未传），不按「是不是默认值」：以默认值为界时，
    # 宿主显式传一个恰好等于默认值的数会被配置段静默推翻。
    # 未传的项取配置段；配置段也没有时不传给执行器，由执行器的构造默认值兜底——
    # 默认值只在执行器一处，这里不另写一份。
    limits: dict[str, Any] = {}
    for param, value, section_key, convert in (
        ("concurrency", concurrency, "max_concurrency", int),
        ("queue_limit", queue_limit, "max_queue_size", int),
        ("queue_timeout_s", queue_timeout_s, "queue_timeout_seconds", float),
        ("max_call_depth", max_call_depth, "max_call_depth", int),
    ):
        if value is not None:
            limits[param] = value  # 显式传入的原样交给执行器，与引入配置段之前一致
        elif remote_invocation is not None:
            configured = getattr(remote_invocation, section_key, None)
            if configured is not None:
                limits[param] = convert(configured)

    executor = RemoteBatchExecutor(
        caller=None,  # 下一步回填
        **limits,
        task_store=task_store,
        call_context=call_context,
        task_factory=task_factory,
        fetch_task_payload=_make_fetch_task_payload(coordinator),
        remote_budget=remote_budget,
        budget_owner=budget_owner,
    )

    async def _register(tool_call_id: str, remote_task_id: str, member_agent_id: str = "") -> None:
        """标识观察者：拿到远端任务标识即登记成员并反查早到回调表（§3.4.3）。

        观察者带**三个**标识：委托关联键、远端任务标识、委托目标（第三参
        `member_agent_id`，是委托目标而非父智能体；单成员路径没有批量种子时靠它）。
        父任务标识不从观察者取，由执行器在派发时置入当前批次上下文。
        旧式两参观察者照旧可调（第三参有默认空值，签名判断见 `RemoteMemberCaller`）。
        """
        await executor.on_member_remote_id(tool_call_id, remote_task_id, member_agent_id=member_agent_id)

    # 会话请求头模式的取值在装配期已校验（`_check_outbound_security_config`：未知模式
    # 当场 ConfigError）。这里必须真的交给调用器——否则配了 `none` 之类的非默认
    # 模式，校验通过、装配通过、南向却照缺省的 `sensitive-excluded` 过滤，客户配了等于
    # 没配且没有任何信号。默认值仍只在调用器构造器一处写。沿革见台账 NAR-0617。
    session_mode = "sensitive-excluded"
    if remote_invocation is not None:
        session_mode = getattr(remote_invocation, "session_headers", None) or "sensitive-excluded"
    caller = RemoteMemberCaller(
        coordinator,
        on_remote_task_id=_register,
        session_store=session_store,
        session_header_mode=session_mode,
    )
    if trajectory_link is not None:
        # 批二：传播副索引挂到成员调用器——派发时它把成员 contextId 登记进索引，
        # 出站 hook 按请求体 contextId 直查后注入 traceparent（不做字符串反解）。
        caller.set_propagation_index(trajectory_link.index)

        # X9：父 run_id 的轮次来源——内存轮次在 TaskStore 装饰器里，
        # Redis 轮次记录（`runtime:run-round:`）是它的跨实例/跨重启落盘，
        # 两处同值，从这里查不侵入装饰器内部。
        async def _parent_run_lookup(parent_task_id: str) -> str:
            round_seq = await trajectory_link.store.get_round(parent_task_id)
            return f"{parent_task_id}#{round_seq or 1}"

        caller.set_parent_run_lookup(_parent_run_lookup)
    executor.attach_caller(caller)
    return executor


class RemoteWiringNotInitialized(RuntimeError):
    """远端装配的初始化钩子没被执行过就发生了委派。

    **不静默退化成「远端不可达」**：那个表现会把排查方向指向网络，
    而真正的原因是宿主没把钩子挂进组合根的 `init_hooks`
    （详设 `Feat-Func-004b` §3.4.6 的第一条硬约束）。
    """


class _DeferredRemoteCaller:
    """占位协调件：同步构造期就位，真正的协调件由异步初始化钩子回填。

    ## 它为什么存在

    远端装配点必须是**异步**的（启动期逐个端点拉卡片，是网络往返），
    而组合根是**同步**的（构造期就要求批次执行器就位，缺件当场报错）。
    两者对不上时，整条远端委派链路在两条入口上都返「未配置」——
    这正是 FEAT-004 有效 0/11 的第三处断点。

    把装配点改成同步（阻塞拉卡片）或把组合根改成异步，都会把这条接缝的代价
    扩散到与远端委派无关的部署上：不配远端的宿主也要为此付一次事件循环或一次阻塞。

    **形态照本仓既有先例**（`bootstrap/cache_wiring.py` 的
    `build_a2a_stores_with_init` 返回「存储 + 初始化钩子」二元组）——
    两处接缝形状相同，用两套写法会让「什么时候该挂钩子」变成要逐处翻代码才知道的事。
    """

    def __init__(self) -> None:
        self._real: Any = None

    def bind(self, real: Any) -> None:
        self._real = real

    @property
    def bound(self) -> bool:
        return self._real is not None

    def call(self, *args: Any, **kwargs: Any) -> Any:
        if self._real is None:
            raise RemoteWiringNotInitialized(
                "远端委派发生时，装配的初始化钩子还没执行过。"
                "宿主须把 `build_remote_batch_runner_with_init` 返回的第二样"
                "挂进组合根的 `init_hooks`——没挂时目录是空的，"
                "而那个表现（远端一直不可达）会把排查方向指向网络。"
            )
        return self._real.call(*args, **kwargs)

    async def get_task_payload(self, *args: Any, **kwargs: Any) -> Any:
        if self._real is None:
            raise RemoteWiringNotInitialized(
                "回查远端任务时，装配的初始化钩子还没执行过。"
            )
        return await self._real.get_task_payload(*args, **kwargs)


def resolve_remote_invocation(runtime_config: Any) -> tuple:
    """配置里的远端寻址：返回 `(discovery, endpoints)`，取值不合法当场拒跑。

    ## 为什么单独成一个函数

    同一条规则只留一处：`build_remote_batch_runner_with_init` 与参考宿主同调本函数，
    宿主在它自己的「没配端点就不装」短路**之前**调用，于是「配错了」在两条路径上是
    同一个结果。两处各自实现时顺序不同，配成 `dynamic` 却没写端点会出现装配函数拒跑、
    宿主却静默返回空。

    参数 runtime_config：运行期配置根，读它的 `a2a.remote_invocation` 段。

    返回的 `endpoints` **已滤掉既没名称也没地址的占位条目**——那种条目表达的是
    「这一段没配」，理由见下面返回处的说明。

    抛 `NotImplementedError`：配成 `dynamic`（本版未实现动态发现）。
    抛 `ValueError`：配成 `static`／`dynamic` 之外的第三个值。沿革见台账 NAR-0618。
    """
    remote_invocation = runtime_config.a2a.remote_invocation
    #: **寻址来源要么静态要么动态，第三个值是配错了**。
    #: 权威 `CL-bd06a8f67e28`（MUST）：「runtime 接入下游 A2A Agent 的目标寻址支持
    #: 两种来源：基于配置的静态 agent card list，或经 FEAT-015 DiscoverAgentCards
    #: 动态拉取 agent card list」；`CL-36c02840fa3d` 要求「必须提供配置项控制静态/动态发现两种方式」。
    #:
    #: **动态那一半本版未实现，此处拒跑而不静默按静态走**：静默退化的表现是
    #: 「配了动态发现却只连得上配置里那几个端点」，部署方会以为发现在工作。
    #: 装配缺失暴露为可诊断的失败，是本特性一贯的形态（详设 §3.4.5）。沿革见台账 NAR-0619。
    discovery = str(getattr(remote_invocation, "discovery", "static") or "static")
    if discovery == "dynamic":
        raise NotImplementedError(
            "配置把远端寻址设成了 `dynamic`（经发现中心拉卡片清单），而本版只实现了 "
            "`static`（读配置里的 endpoints 清单）。**拒跑而不是按静态走**——"
            "静默退化的表现是「配了动态发现却只连得上配置里那几个」，"
            "部署方会以为发现在工作。要么改回 `static` 并把端点写进 endpoints，"
            "要么等动态发现落地。"
        )
    if discovery != "static":
        raise ValueError(
            f"远端寻址来源 `{discovery}` 不是 `static` 也不是 `dynamic`——"
            f"配错的值不给默认，否则错配会静默地按静态跑。"
        )
    #: **全占位的条目不算「配了端点」。** `RemoteEndpointConfig()` 这样既没名称也没
    #: 地址的默认实例，配置类自己的说明写着它表达的是「这一段没配」；只看元组长度时，
    #: 同一个对象在配置层是「没配」、在装配层是「配了一个」：照样装出批次执行器并开一个
    #: HTTP 客户端，而目录里那唯一一项的键与地址都是空串，**永远选不中**。这正是详设 §3.4.6
    #: 第三条硬约束要防的「装配了但永远查不到目标」——它与「未装配即报错」的排查
    #: 路径完全不同。
    #:
    #: **只滤两样都没写的**：写了一半的条目在 `RemoteEndpointConfig.__post_init__`
    #: 就当场拒收了，到不了这里。此处用 `or` 而不是 `and`，是为了让没经过那道校验的
    #: 鸭子类型对象也落到同一判定上，而不是从这里漏过去。沿革见台账 NAR-0620。
    endpoints = tuple(
        e
        for e in (getattr(remote_invocation, "endpoints", ()) or ())
        if getattr(e, "agent_id", "") or getattr(e, "url", "")
    )
    return discovery, endpoints


def merge_remote_endpoints(
    global_endpoints: Sequence[Any], local_endpoints: Sequence[Any]
) -> tuple[Any, ...]:
    """实例级远端目录：全局端点加实例局部端点，装配期同步合并、结果冻结（§4.8）。

    规则（枚举，无分支顺序）：
    - 全局对全部实例生效，来自 `a2a.remote-invocation.endpoints`；
    - 局部不同名 → 追加（在全局之后，保持局部登记顺序）；
    - 局部同名 → 用局部**完整条目**替换，不逐字段合并、不继承全局同名项任何字段
      （超时取局部值，未填取结构默认；转发白名单取局部值，未填为空）；
    - 局部为空或空列表 → 返回全局原样，**不表示禁用全部**；
    - 校验：局部内名字重复、名字或地址空白、半写条目 → 装配期失败（抛 `ValueError`）。

    纯函数：重复调用结果相同。端点结构沿用 `RemoteEndpointConfig` 的字段面
    （`agent_id`／`url`／`timeout_s`／`forward_metadata_keys`）；名字精确匹配、区分
    大小写、不做空白归一。全局列表自身的重名由既有配置校验拒绝，此处只校验局部。
    """
    merged: dict[Any, Any] = {}
    for e in global_endpoints or ():
        agent_id = getattr(e, "agent_id", "")
        if agent_id:
            merged[agent_id] = e
    seen: set[Any] = set()
    for e in local_endpoints or ():
        agent_id = getattr(e, "agent_id", "")
        url = getattr(e, "url", "")
        # 纯空白等同没写（C26）：只判真值会放过 `'   '`，装配期本该失败的半写条目混进目录。
        if not str(agent_id or "").strip() or not str(url or "").strip():
            raise ValueError(
                f"实例局部远端端点写了一半：名称 {agent_id!r}、地址 {url!r}——"
                f"两者要么都写、要么都不写。"
            )
        if agent_id in seen:
            raise ValueError(f"实例局部远端端点名字重复：{agent_id!r}——同一实例内目录键必须唯一。")
        seen.add(agent_id)
        merged[agent_id] = e
    return tuple(merged.values())


def build_remote_batch_runner_with_init(
    runtime_config: Any,
    *,
    httpx_client: Any,
    task_store: Any,
    task_factory: Any,
    call_context: Any = None,
    session_store: Optional[SessionRequestStore] = None,
    trajectory: Any = None,
    trajectory_link: Any = None,
    handler: Any = None,
    security: Any = None,
    endpoints: Optional[Sequence[Any]] = None,
    remote_budget: Optional[Any] = None,
    budget_owner: Any = None,
) -> tuple:
    """组合根要的两样：`(batch_runner, init_hook)`。

    **未配置任何端点时返回 `(None, None)`**：调用方原样传给组合根即可。
    不构造一个空目录的执行器——那会把 §3.4.5 的「未装配即报错」变成
    「装配了但永远查不到目标」，两者的排查路径完全不同（§3.4.6 第三条硬约束）。

    参数 httpx_client：**生命周期归调用方**，与 `build_remote_coordinator` 同一约定。
        本函数不造它、也不关它——组合根被嵌在宿主进程里，
        谁开谁关是宿主的决定。

    参数 task_store：必须是未经对外视图包装的原始存储（§3.4.4），
        由 `build_remote_batch_runner` 在装配期拒收对外视图。

    参数 handler：执行处理器。给了就把**远端代理工具的安装件**注入它
        （`set_remote_tools`），安装件读的目录就是初始化钩子里拉卡片填充的那一个。
        对齐上游 `AgentCoreExtAutoConfiguration` 按远端目录建 `RemoteA2aToolInstaller`
        并注入 `JiuwenCoreAgentExtHandler`。**不给则经 `AgentCoreHandler` 执行的父智能体
        看不到任何远端工具**——批次执行器装好了，却没有东西会产出委派。
        处理器没有注入入口时记告警、照常装配。

    参数 security：出站安全件（Feat-Func-043b，``OutboundSecurity``）。不传即引入前
        行为；有端点启用目标 TLS 而未传 → 同步拒跑（``tls_config/security_missing``，
        E22，不静默按未配置处理）。同步装配阶段的安全配置检查在端点读取后
        （``_check_outbound_security_config``：E17/E22/E23 与 E01–E05）。
    """
    #: 这一段（上限、开关等）后面还要用，与寻址校验是两件事，各取各的。
    remote_invocation = runtime_config.a2a.remote_invocation
    #: 取值校验与端点读取都在 `resolve_remote_invocation` 里——**规则只留一处**，
    #: 参考宿主调的是同一个函数（见那边的说明：两处实现、顺序不同，
    #: 曾让「配了动态发现却没写端点」在宿主那条路上静默返回空）。
    _discovery, config_endpoints = resolve_remote_invocation(runtime_config)
    # 显式端点覆盖（托管按实例合并全局与局部）优先；未给出时沿配置解析（旧入口零影响）。
    endpoints = config_endpoints if endpoints is None else tuple(endpoints)
    if not endpoints:
        return None, None

    #: 同步装配阶段的安全配置检查（Feat-Func-043b §6.3②）：端点已确认存在才查，
    #: 无端点的部署不因这段配置未用的取值而拒跑；错误不受 init_fail_fast 影响。
    _check_outbound_security_config(
        security,
        endpoints,
        getattr(remote_invocation, "session_headers", "sensitive-excluded"),
    )

    #: 目录**在装配期就建出来**，初始化钩子只负责填充它：安装件要在同步装配期交给处理器。
    directory = RemoteAgentDirectory()
    if handler is not None:
        _inject_remote_tools(handler, directory)

    deferred = _DeferredRemoteCaller()
    runner = build_remote_batch_runner(
        deferred,
        task_store=task_store,
        task_factory=task_factory,
        call_context=call_context,
        session_store=session_store,
        trajectory_link=trajectory_link,
        remote_invocation=remote_invocation,
        remote_budget=remote_budget,
        budget_owner=budget_owner,
    )

    async def _init() -> None:
        from agent_runtime.adapters.outbound.remote.config import (  # noqa: PLC0415
            RemoteEndpoint,
        )

        agent_config = RemoteAgentConfig(
            endpoints=tuple(
                RemoteEndpoint(
                    agent_id=e.agent_id,
                    url=e.url,
                    timeout_s=e.timeout_s,
                    forward_metadata_keys=tuple(e.forward_metadata_keys or ()),
                    tls=e.tls,  # Feat-Func-043b：端点级目标 TLS 从配置层复制（§6.3）
                )
                for e in endpoints
            ),
        )
        coordinator, _directory = await build_remote_coordinator(
            agent_config,
            httpx_client=httpx_client,
            remote_invocation=remote_invocation,
            trajectory=trajectory,
            trajectory_link=trajectory_link,
            directory=directory,
            security=security,  # Feat-Func-043b：内部协调件路径同参传安全件
        )
        # **端点全部拉不到卡片时构件仍然存在、逐个目标降级**（§3.4.6 第二条硬约束）：
        # 整体不构造会让「一个端点配错」放大成「远端能力整体消失」。
        # 目录自己按端点降级，这里只负责把协调件接上。
        deferred.bind(coordinator)

    return runner, _init


def _inject_remote_tools(handler: Any, directory: RemoteAgentDirectory) -> None:
    """按目录建远端代理工具的安装件并注入处理器；处理器没有注入入口时告警。

    **安装件的导入放在这里**：它依赖执行框架的中断轨基类，不配远端的部署不该为它付导入代价。
    """
    from agent_runtime.adapters.outbound.remote.delegation_rail import (  # noqa: PLC0415
        RemoteToolInstaller,
    )

    setter = getattr(handler, "set_remote_tools", None)
    if not callable(setter):
        _logger.warning(
            "远端编排已装配，但处理器没有 set_remote_tools 入口（%s）——"
            "远端代理工具不会经装配入口装到它的智能体上",
            type(handler).__name__,
        )
        return
    setter(RemoteToolInstaller(directory))
