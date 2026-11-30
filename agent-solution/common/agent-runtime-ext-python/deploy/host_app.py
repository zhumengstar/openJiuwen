# coding: utf-8
# 超长行全在注释与文档串：权威路径必须连写才可复制跳转，Markdown 表格断行即损坏。
# 对齐上游 checkstyle 对 Javadoc 续行的同类排除；代码行宽由 ruff formatter 保证。
# pylint: disable=line-too-long,no-self-use,add-staticmethod-or-classmethod-decorator


"""参考宿主装配：把本版 runtime 装成一个可替换存量服务的进程。

## 这个文件为什么存在

本版是**嵌入宿主的 SDK**，不是一个开箱可执行的服务——它导出装配工厂
（`create_rest_app` / `create_a2a_app`），由宿主决定装什么处理器、接什么存储、
挂什么路由。存量 `a2a_service` 则是一个完整应用。

于是「用本版替换存量」这句话缺一个东西：**宿主装配**。没有它，测试人员
拿到仓库也起不来服务。本文件补的就是这一段，把两个入口按存量的对外形态
拼成一个进程。

## 它不是产品件

参考装配的定位是**受测装置**：真实宿主会有自己的配置体系、鉴权、可观测接入，
那些不属 runtime 的职责，本文件也不代劳。它只保证一件事——
**对外可观察的面与存量一致**，从而黑盒用例可以两侧对照着跑。

## 两档后端

黑盒验证有两类目标，它们对后端的要求相反：

| 档 | 后端 | 验什么 | 为什么必须是这个后端 |
|---|---|---|---|
| 契约档 | 确定性替身 | 报文形态、事件类型、错误信封、状态码 | 真实智能体输出不确定，逐字节比对无从谈起 |
| 贯通档 | 真实 agent-core | 请求真的驱动了执行、答复真的回来了 | 替身证明不了链路通 |

由 `RUNTIME_BACKEND` 选择，默认契约档（无外部依赖、可重复执行）。
**两档跑的是同一套装配代码**，差别只在注入的处理器——否则契约档验过的东西
在贯通档上未必成立。

## 与存量对外面的差异

三处，均为设计既定，不是缺陷：

| 面 | 存量 | 本装配 | 依据 |
|---|---|---|---|
| `/health` | 应用自带 | **宿主提供**（本文件提供） | 健康检查属应用装配层，不属 runtime |
| 模拟工具路由 | 有 | **不提供** | 存量的开发期工具，非对外契约面 |
| 站点根卡片端点 | 无 | **提供两条** | 协议要求卡片发现在站点根；存量无调用方指向它们，新增不改变既有路径行为 |
| 无尾斜杠协议路径 | 回 307 重定向 | **直接承载** | 权威要求两条路径都承载；跟随重定向的客户端照常成功、少一次往返 |
"""

from __future__ import annotations

import asyncio
import logging
import os
from types import SimpleNamespace
from typing import Any, AsyncIterator

from fastapi import FastAPI
from fastapi.responses import JSONResponse

from agent_runtime.adapters.inbound.rest.mobile_bank import MobileBankChannel
from agent_runtime.adapters.inbound.rest.router import build_rest_router
from agent_runtime.bootstrap.a2a_app import create_a2a_app
from agent_runtime.bootstrap.cache_wiring import build_a2a_stores_with_init, build_task_store_ttl
from agent_runtime.bootstrap.concurrency_wiring import build_task_concurrency

# `ConfigSource` / `SourceKind` **必须是模块级导入，不能放函数里**：
# 下面的装配处用条件表达式引用它们，而条件为假时不求值——
# 未配置配置文件时看起来一切正常，一旦部署方配上
# `OPENJIUWEN__SERVICE__CONFIG_FILE` 才在启动期抛 NameError。
from agent_runtime.bootstrap.config.loader import ConfigLoader, ConfigSource, SourceKind
from agent_runtime.bootstrap.config.runtime_config import RuntimeConfig
from agent_runtime.bootstrap.extension_wiring import resolve_credential_decryptor
from agent_runtime.domain.result import QueryChunk, QueryResponse
from agent_runtime.ports.secret import SecretValue

#: 装配期的降级与拒装都要留痕——「没配这个能力」与「配了但装不上」
#: 在读数上长得一样，不说清楚的话部署方会以为已经生效。
_log = logging.getLogger(__name__)

#: 单次回调投递的墙钟上限（秒）。权威 FEAT-001 L2 §6.2 没有投递超时配置项，故不做成配置键。
#: **不是重试策略**——投递失败只记边界事件、不重试。
_PUSH_DELIVERY_TIMEOUT_S = 10.0

#: 服务身份。写进南向报文的会话上下文与 A2A 卡片，两处都是对外可观察的。
AGENT_ID = os.environ.get("RUNTIME_AGENT_ID", "mobile_bank_agent")

#: 监听端口。与存量默认值一致，替换时不需要改调用方配置。
PORT = int(os.environ.get("RUNTIME_PORT", "8090"))

#: 对外基址，用于 A2A 卡片里声明自身端点。远端调用方按卡片回连，写错即回连不上。
SELF_URL = os.environ.get("RUNTIME_SELF_URL", f"http://127.0.0.1:{PORT}/a2a/")

#: 后端选择：`fixture`（确定性替身，默认）或 `agentcore`（真实执行后端）。
BACKEND = os.environ.get("RUNTIME_BACKEND", "fixture")

#: 替身的帧间延迟（秒），默认零。
#:
#: **关停排水那条用例离了它无法执行**：替身瞬间产完三帧，流在信号发出前就结束了，
#: 于是「排水生效」与「流本来就没了」两种情形读数相同——用例恒过，什么也没验到。
#: 拉开帧间隔，流才在关停时刻真的处于在途状态。
#:
#: 只影响产出节奏，不影响帧内容——其余用例的预期值不因它变化。
FIXTURE_DELAY_S = float(os.environ.get("RUNTIME_FIXTURE_DELAY_S", "0"))


# ── 契约档：确定性替身 ──────────────────────────────────────────

#: 固定事件序列。**用例的预期值以此为准**——序列一改，预期全部作废。
#: 形态取自存量真实帧序（单个子智能体从开始到完成）。
FIXTURE_EVENTS: list[tuple[str, str, str, dict]] = [
    ("thought", "先看一下账户", "", {}),
    ("tool_start", "调用查询", "query_balance", {}),
    ("final_answer_chunk", "余额为 100.00 元", "", {}),
]

#: 替身的终答文本。聚合响应的 answer 位取它。
FIXTURE_ANSWER = "余额为 100.00 元"


class _FixtureHandler:
    """产出固定结果序列的处理器。

    **不依赖任何外部服务**——无模型、无网络、无存储。这让契约档的用例
    可重复执行：同一请求任意次数得到同一响应，读数差异只可能来自被测代码。
    """

    agent_id = AGENT_ID
    priority = 0

    def is_healthy(self) -> bool:
        return True

    async def stream_query(self, request: Any) -> AsyncIterator[QueryChunk]:
        for event_type, content, plugin, data in FIXTURE_EVENTS:
            if FIXTURE_DELAY_S:
                await asyncio.sleep(FIXTURE_DELAY_S)
            yield QueryChunk.of_event(event_type, content=content, data=data, plugin=plugin)
        yield QueryChunk.of_final_answer(FIXTURE_ANSWER)

    async def query(self, request: Any) -> QueryResponse:
        """非流式聚合：drain 自身流取终答。

        **返回类型须是 `QueryResponse`**——端口 `agent_runtime/ports/handler.py` 就是这么
        声明的，三个真实处理器实现也都这么产。此前本替身返回的是最后一个结果块，
        与端口声明不符：装配期的契约校验只比成员面与签名，**不比返回类型**，
        故这类偏差在装配期看不见，要到消费方按 `{result, conversation_id}` 取值时才现形。
        """
        answer = ""
        async for chunk in self.stream_query(request):
            if chunk.is_answer:
                answer = chunk.content
            elif chunk.is_completion and chunk.content and not answer:
                answer = chunk.content  # 完成正文只作回落（Feat-Func-002b §4.4）
        return QueryResponse(result=answer, conversation_id=getattr(request, "conversation_id", ""))

    async def start(self) -> None:
        """参考宿主不需要启动期动作。"""

    async def stop(self) -> None:
        """参考宿主不需要关停期动作。"""

    async def clear_session(self, conversation_id: str) -> None:
        """参考宿主不持会话态，无可清理。"""


# ── 贯通档：真实执行后端 ────────────────────────────────────────


#: 贯通档的工作流标识。
WORKFLOW_ID = os.environ.get("RUNTIME_WORKFLOW_ID", "blackbox_wf")


def _register_workflow() -> None:
    """注册一条透传工作流。

    **必须在事件循环内调用**：工作流编译过程使用异步原语，模块导入期调用会失败。
    故它由初始化钩子在启动阶段触发，不在模块顶层执行。

    形态取自已跑通的部署级端到端入口（`e2e_server.py`），
    不是照着接口文档推的——这段构造此前凭印象写成 `add_node`／`add_edge`／`compile`
    三个并不存在的方法，服务在导入阶段即崩溃，而契约档不走这条分支、全程没暴露。
    """
    from openjiuwen.core.runner import Runner
    from openjiuwen.core.workflow import (
        End,
        Start,
        Workflow,
        WorkflowCard,
        WorkflowComponent,
    )

    class _StartNode(Start):
        def __init__(self, node_id: str) -> None:
            super().__init__()

        async def invoke(self, inputs, session, context):  # noqa: ANN001
            return inputs

    class _PassNode(WorkflowComponent):
        def __init__(self, node_id: str) -> None:
            super().__init__()
            self.node_id = node_id

        async def invoke(self, inputs, session, context):  # noqa: ANN001
            return inputs

    class _EndNode(End):
        def __init__(self, node_id: str) -> None:
            super().__init__()

        async def invoke(self, inputs, session, context):  # noqa: ANN001
            return inputs

    card = WorkflowCard(id=WORKFLOW_ID, name=WORKFLOW_ID, version="1")
    flow = Workflow(card=card)
    flow.set_start_comp("start", _StartNode("start"), inputs_schema={"query": "${query}"})
    flow.add_workflow_comp(
        "node_a", _PassNode("node_a"), inputs_schema={"output": "${start.query}"}
    )
    flow.set_end_comp("end", _EndNode("end"), inputs_schema={"result": "${node_a.output}"})
    flow.add_connection("start", "node_a")
    flow.add_connection("node_a", "end")
    Runner.resource_mgr.add_workflow(flow.card, lambda: flow)


async def _init_workflow() -> None:
    """初始化钩子：在处理器启动之前注册工作流。

    **不能用框架的启动事件装饰器**：组合根已把生命周期挂成标准的应用生命周期钩子，
    二者互斥——用事件装饰器注册会静默不执行，运行期取到空的工作流实例才暴露。
    组合根为此提供初始化钩子参数。
    """
    _register_workflow()


def _build_agentcore_handler() -> Any:
    """接真实执行后端。

    **惰性导入**：契约档不该因为环境里没装执行后端而起不来。把导入放在
    函数里，缺依赖时只有贯通档报错，且报的是「选了贯通档但依赖缺失」
    这个真实原因，不是一句模块找不到。
    """
    from openjiuwen.core.runner import Runner

    from agent_runtime.adapters.outbound.agentcore.handler import WorkflowAgentHandler

    # 构造参数是位置形式的「标识 + 执行器」，不是关键字形式。
    return WorkflowAgentHandler(WORKFLOW_ID, Runner)


# ── 共享存储 ────────────────────────────────────────────────────


class _TokenAuthorizer:
    """回调鉴权：请求头里的令牌与配置值相符即放行。

    **只为让回调入口在黑盒下可测**。真实宿主须用签名校验、双向证书一类的机制——
    共享令牌一旦泄漏，任何人都能触发回灌。

    **默认不注入**：未配置令牌时装配根本不构造本件，回调入口一律拒绝，
    与生产默认一致。要测回调三态的测试人员显式配 `RUNTIME_CALLBACK_TOKEN`。
    """

    def __init__(self, expected: str) -> None:
        self._expected = expected

    async def authorize(self, headers: dict, body: dict) -> bool:
        for key, value in (headers or {}).items():
            if key.lower() == "x-callback-token":
                return str(value) == self._expected
        return False


def _build_callback_authorizer() -> Any:
    token = os.environ.get("RUNTIME_CALLBACK_TOKEN", "")
    return _TokenAuthorizer(token) if token else None


def _build_push_notification_pair(runtime_config: Any, redis_client: Any, ttl: Any = None) -> tuple:
    """按配置构造**终态回调的出站两件及其关停钩子**：返回（配置存储, 投递件, 关停钩子）三元组。

    关停钩子关掉投递件新开的 HTTP 客户端，由调用方挂进宿主的关停序列；
    三个前提任一不满足时三者皆为空。

    ## 这个函数此前不存在，而缺它就等于这项能力永远关着

    `create_a2a_app` 早就收 `push_config_store`／`push_sender` 两个形参，
    投递件 `TrustedWebhookSender` 与配置存储 `RedisPushNotificationConfigStore`
    也都写好了；参考宿主传了回调**入站**那两件（判重存储、鉴权件），
    偏偏没传出站这两件。**机件齐、装配缺**，读数上看起来能力在那儿。

    ## 三个前提缺一不可，缺了就如实返回空、并说清缺的是哪一个

    - **配置里打开**（权威键 `openjiuwen.service.a2a.push-notifications`）：默认关，未配置时
      不声明 `pushNotifications` 能力位。`create_a2a_app` 的能力门读的是**同一个**键——本函数
      不另设开关。加载器按宽松绑定匹配键名，权威 YAML 的横杠写法与蛇形、驼峰写法等价；
      环境变量为 `OPENJIUWEN__SERVICE__A2A__PUSH_NOTIFICATIONS`。
      **本函数只造投递两件，不造回灌通路**：参考宿主只在配置了远端端点
      （`openjiuwen.service.a2a.remote_invocation.endpoints` 非空）时才注入批次执行件，而能力门要求
      回灌通路在场，故未配远端端点时开关打开后卡片仍不声明、接收入口仍回未实现。
    - **有共享存储**：配置存储要跨副本才成立——回调配置写在一个副本、
      任务在另一个副本到达终态时读到空，通知永远投不出去。
      **这里不给进程内兜底**：入站判重那一侧给兜底是为了让端点在黑盒下可达，
      而出站这一侧的兜底会造出一个「配了却投不到」的形态，比不开更难查。
    - **装得上 httpx**：投递件要一个异步 HTTP 客户端。

    ## 过期时间与 Task 快照是同一个

    ``ttl`` 由调用方按 `build_task_store_ttl` 取（与快照同一份配置算出、值相同）。不传时配置存储取默认
    604800 秒，宿主调过快照存活期（配置文件或存量 `REDIS_SESSION_TTL`）时回调配置就与快照错开。

    ## 两件共用同一份 settings

    分成两份时，改一处配置只有一侧生效——注册那一侧按新上限校验、
    投递那一侧还按旧上限截断，两者的分歧没有任何东西会报出来。
    """
    if not runtime_config.a2a.push_notifications:
        return None, None, None
    if redis_client is None:
        _log.warning(
            "配置打开了终态回调（openjiuwen.service.a2a.push-notifications=true），"
            "但没有共享存储可用——**不装**。回调配置要跨副本才成立："
            "配置写在一个副本、任务在另一个副本到达终态时读到空，通知永远投不出去。"
            "请一并配上 openjiuwen.service.middleware 段。"
        )
        return None, None, None
    try:
        import httpx  # noqa: PLC0415
    except ImportError:
        _log.warning("配置打开了终态回调，但装不上 httpx——**不装**，投递件没有 HTTP 客户端可用。")
        return None, None, None

    from agent_runtime.adapters.inbound.a2a.webhook import (  # noqa: PLC0415
        RedisPushNotificationConfigStore,
        TrustedWebhookSender,
        WebhookSettings,
    )

    #: 回调目标的放行清单取 `openjiuwen.service.a2a.callback-allowed-hosts`（上游 `callbackAllowedHosts`）：
    #: 清单外的目标只有解析出的地址全是公网才放行，环回与私网的接收端要写进清单。
    settings = WebhookSettings(enabled=True, allowed_hosts=list(runtime_config.a2a.callback_allowed_hosts))
    store = RedisPushNotificationConfigStore(redis_client, settings=settings, ttl=ttl)
    #: 本宿主自己开的客户端，自己关（与 `_build_remote_orchestration` 同一条纪律）。
    client = httpx.AsyncClient(timeout=_PUSH_DELIVERY_TIMEOUT_S)
    try:
        sender = TrustedWebhookSender(client, store, settings=settings)
    except BaseException:
        # 投递件构造失败时客户端还没交给任何人，当场收回。
        _close_clients_now(client)
        raise

    async def _close() -> None:
        await client.aclose()

    _log.info(
        "终态回调已装配：内联上限 %d 字节、单次投递超时 %.1f 秒",
        settings.max_inline_bytes, _PUSH_DELIVERY_TIMEOUT_S,
    )
    return store, sender, _close


def _call_closing_on_failure(closers: tuple, fn: Any, *args: Any, **kwargs: Any) -> Any:
    """调 `fn`；它抛异常时先把 `closers` 逐个收回再原样抛出（见 `_close_clients_now`）。

    装配中途失败时，已经开出的 HTTP 客户端交给了一个不会启动的应用，没有人会关它们。
    """
    try:
        return fn(*args, **kwargs)
    except BaseException:
        _close_clients_now(*closers)
        raise


def _close_clients_now(*closers: Any) -> None:
    """装配失败时把已开的客户端逐个当场收回（空值跳过）：带 `aclose` 的客户端，或零参的关闭协程函数（终态回调那一对
    交出来的就是后者）。

    收回走 SDK 的 `close_now`，与缓存装配同一份：逐个收、互不牵连，出错或被取消只记类型、不盖住调用方正要重新抛出的
    装配错误（此前这里另写一份，以 `exc_info=True` 记插件异常正文、被取消时盖掉原错误，镜像检视 2026-10-27 实测）。
    在运行中的事件循环里交出去的关闭任务留在 `_PENDING_CLOSES`，完成即移出。`close_now` 不收可调用对象（基座公开
    方法不含可调用对象参数），关闭协程函数在这里包成带 `aclose` 的对象。
    """
    from agent_runtime.bootstrap.cache_wiring import close_now  # noqa: PLC0415

    for closer in closers:
        if closer is not None:
            target = closer if hasattr(closer, "aclose") else SimpleNamespace(aclose=closer)
            close_now(target, keep=_PENDING_CLOSES)


#: 在运行中的事件循环里交出去的收回任务。**留引用**：循环只持弱引用，
#: 无引用的任务可能在关完之前被回收。完成即移出。集合归宿主持有，基座不持模块级可变状态。
_PENDING_CLOSES: set = set()


def _remote_http_client(endpoints: Any) -> Any:
    """远端编排用的 HTTP 客户端：远端调用请求的读超时与最长的那个端点调用超时对齐，其余照 httpx 默认值。

    **远端调用的读超时不能取 httpx 默认的 5 秒**：应答头到达之前的读超时属可重发的传输故障（照上游
    `isRetryableTransportFailure`：网络层故障含读超时即重发），而远端还在处理、只是 5 秒内没回应答头。
    取默认值时，任何超过 5 秒才回应答头的健康远端（非流式远端任务跑得久，或流式远端推迟发事件流应答头）
    都会被原样投递 4 次、执行 4 次，最后仍判不可达。上游的协议库客户端（a2a-java `JdkA2AHttpClient`）
    请求上不设超时，慢远端只由端点调用超时收束；存量的出站客户端同样关掉了读超时
    （`httpx.Timeout(..., read=None)`，读流空档超过 5 秒会误杀正在执行的子智能体）。

    **取最长的端点调用超时而不是关掉**：调用超时（协调件的 `asyncio.timeout`）在请求发出之前就开始计时，
    读超时从请求发出之后才起算，二者等长时读超时不会先于调用超时触发，对远端调用与关掉读超时等价。

    **只放宽远端调用的请求，按请求钩子逐个改**：同一个客户端还用来拉远端卡片（启动装配时逐个端点 GET），
    卡片拉取照旧是默认的 5 秒——整个客户端放宽，一个接受连接却不应答的卡片端点会把启动装配挂到调用超时
    （上游的卡片发现也是另一个客户端）。远端调用在 JSON-RPC 下全是 POST（发送、流式发送、订阅、查询、取消），
    故按 POST 放宽；连接、写与连接池等待仍是默认的 5 秒，这三步失败时请求还没被远端受理，照上游重发是安全的。
    """
    import httpx  # noqa: PLC0415  与下方装配同一个延迟导入：没装 httpx 时不装远端编排

    from agent_runtime.adapters.outbound.remote.config import (  # noqa: PLC0415
        DEFAULT_REMOTE_TIMEOUT_S,
    )

    read_s = max(
        (float(getattr(e, "timeout_s", DEFAULT_REMOTE_TIMEOUT_S)) for e in endpoints),
        default=DEFAULT_REMOTE_TIMEOUT_S,
    )

    async def _invocation_read_timeout(request: Any) -> None:
        if request.method == "POST":
            timeout = dict(request.extensions.get("timeout") or {})
            timeout["read"] = read_s
            request.extensions["timeout"] = timeout

    return httpx.AsyncClient(event_hooks={"request": [_invocation_read_timeout]})


def build_outbound_security(runtime_config: Any, endpoints: Any, *, decryptor: Any = None) -> Any:
    """按配置建出站安全件（Feat-Func-043b 详设宿主接线表第 2 步）。

    构造条件：任一端点 ``tls.enabled=true`` 才建，否则返回 ``None``（未配置即不变：
    参考宿主不注入认证扩展、involves 退化为 tls.enabled，没有端点启用目标 TLS 时安全件
    没有可接管端点，建了也无消费方）。**不以 security 段存在为条件**（详设 §4.10 接线表
    第 2 步、§6.3）：配置没写该段时取缺省段，只用 ``ref: inline`` 的端点照样构造。

    凭据解密件按详设接线表第 1 步由调用方解出后传入（参考宿主在创建应用处已为会话
    存储解过一次，不再解析第二次）；``decryptor`` 未传时内部解析（其他调用方行为
    不变）。

    **与认证扩展落点的耦合（防后漏）**：参考宿主不注入认证扩展（详设 §4.10：认证
    扩展由嵌入宿主的应用注入，参考宿主只是黑盒验证装置），故构造条件退化为
    ``tls.enabled``；嵌入宿主的构造按 involves 语义——认证扩展存在 **或** 任一端点
    ``tls.enabled`` 都建——那一层（e2e 的嵌入宿主测试，M5 批次④）自有钉桩，本函数
    不持认证扩展来源。
    """
    from agent_runtime.bootstrap.config.runtime_config import SecurityConfig  # noqa: PLC0415

    security_cfg = getattr(runtime_config, "security", None) or SecurityConfig()

    def _has_enabled_target_tls(endpoint) -> bool:
        """端点是否带「启用的目标 TLS」——两跳属性，单独成函数免得推导式变复杂。"""
        tls = getattr(endpoint, "tls", None)
        return tls is not None and bool(getattr(tls, "enabled", False))

    involved = [e for e in endpoints if _has_enabled_target_tls(e)]
    if not involved:
        return None
    from agent_runtime.adapters.outbound.security.outbound_security import (  # noqa: PLC0415
        OutboundSecurity,
    )
    if decryptor is None:
        from agent_runtime.bootstrap.extension_wiring import (  # noqa: PLC0415
            resolve_credential_decryptor as _resolve_credential_decryptor,
        )
        decryptor = _resolve_credential_decryptor(runtime_config)

    return OutboundSecurity(
        global_tls=security_cfg.tls,
        authenticator=None,
        decryptor=decryptor,
    )


def _build_remote_orchestration(
    runtime_config: Any,
    task_store: Any,
    session_store: Any,
    *,
    handler: Any = None,
    decryptor: Any = None,
) -> tuple:
    """按配置装远端编排；返回 `(批次执行器, 初始化钩子, 关停钩子)`，未配置端点时三个都是 `None`。

    `handler` 给了就把远端代理工具的安装件注入它（`build_remote_batch_runner_with_init`
    的同名参数）：不注入，父智能体看不到任何远端工具，批次执行器装了也等不到委派。

    `decryptor`（Feat-Func-043b 详设接线表第 1 步）：凭据解密件由创建应用处解出后
    传入，`build_outbound_security` 不再解析第二次；未传时安全件内部自解析。

    **传给批次执行器的必须是未经对外视图包装的原始存储**：批次快照以影子任务为载体，
    包成视图后一条快照也读不到——批次标识无法跨轮保持、回调无法认领，
    而两者都不报错。装配层对此在装配期拒收对外视图，不把故障推迟到委派发出时。

    httpx 客户端在这里构造、**生命周期归本宿主**：组合根嵌在宿主进程里，
    谁开谁关是宿主的决定，不是 SDK 的。
    """
    from agent_runtime.bootstrap.remote_wiring import (  # noqa: PLC0415
        build_remote_batch_runner_with_init,
        resolve_remote_invocation,
    )

    #: **取值校验排在「没配端点就不装」之前。**
    #: 此前本函数自己先判「没端点就返回两个空」，而拒跑规则只长在下层装配函数里，
    #: 于是「配成 dynamic 却没写端点」在部署方走的这条路上**静默不装**——
    #: 而正文声称的是装配期拒跑并给出可诊断信息。社区评审 2026-09-18 从这里进来。
    #: 现在两处调同一个 `resolve_remote_invocation`，规则只留一处。
    _discovery, endpoints = resolve_remote_invocation(runtime_config)
    if not endpoints:
        return None, None, None
    try:
        import httpx  # noqa: PLC0415, F401  只判装没装，客户端在 `_remote_http_client` 里建
    except ImportError:
        _log.warning("配置声明了远端端点，但装不上 httpx——**不装**，远端调用没有 HTTP 客户端可用。")
        return None, None, None

    from a2a.types.a2a_pb2 import Task  # noqa: PLC0415

    # Feat-Func-043b：任一端点启用目标 TLS 才建安全件（详设接线表第 2 步；未传即
    # 引入前行为；端点启用目标 TLS 而无 security 段 → 下层装配函数同步拒跑 E22，
    # 不静默按未配置处理）；凭据解密件由创建应用处传入，不再解析第二次。
    security = build_outbound_security(runtime_config, endpoints, decryptor=decryptor)

    client = _remote_http_client(endpoints)
    #: **客户端已经开着了，而下面这一步可能抛。** 装配层会在装配期拒收对外视图包装的
    #: 存储（见本函数开头那段），那是刻意的当场失败；但此前失败会把刚开的客户端一起丢下，
    #: 没有任何关闭路径走到——实测（2026-09-20）：令装配函数抛错，已建出客户端 1 个、
    #: 已关闭 0 个。异常传出去是对的，**带着一个没人关的连接池传出去不是**。
    #:
    #: **不把下层校验搬到客户端构造之前**：那等于把同一条规则在宿主里再实现一遍，
    #: 正是社区评审 2026-09-18 抓到的「同一条规则两处实现、两处顺序还不同」那个缝。
    try:
        runner, init = build_remote_batch_runner_with_init(
            runtime_config,
            httpx_client=client,
            task_store=task_store,
            task_factory=Task,
            session_store=session_store,
            handler=handler,
            security=security,
        )
    except BaseException:
        _close_clients_now(client)
        raise

    async def _close_client() -> None:
        #: **谁开谁关。** 此前只有文档串写着「生命周期归本宿主」，而本宿主一个关停
        #: 钩子都没交出去，客户端连接到进程退出都不会被主动关闭。
        #: 社区评审 2026-09-18 指出的就是这一条：注释声称了所有权，代码没兑现。
        await client.aclose()
        # Feat-Func-043b：与关共享客户端同时关安全件（专属 httpx 客户端）。
        if security is not None:
            await security.aclose()

    _log.info("远端编排已装配：%d 个端点（%s）", len(endpoints),
              ", ".join(e.agent_id for e in endpoints))
    return runner, init, _close_client


class _InProcessCallbackCache:
    """回调判重存储的进程内实现。

    **只为让回调端点在黑盒下可达**。生产宿主须接共享存储——判重要跨副本才有意义，
    进程内实现在多副本下等于没有判重。
    """

    def __init__(self) -> None:
        self._data: dict[str, Any] = {}

    async def setnx(self, key: str, value: Any, *, ttl_s: int | None = None) -> bool:
        if key in self._data:
            return False
        self._data[key] = value
        return True

    async def get(self, key: str) -> Any:
        return self._data.get(key)

    async def set(self, key: str, value: Any, *, ttl_s: int | None = None) -> None:
        self._data[key] = value

    async def delete(self, key: str) -> None:
        self._data.pop(key, None)

    # ── 端口协议的其余成员 ──
    # **真做而非假装**：内存字典的读写语义与真实客户端同构。装配期按契约校验，
    # 缺一项即被拒收——此前只实现了四个方法，参考宿主因此 import 即崩，
    # 而部署级探针跑的是另一套服务端，正好绕开这里。
    async def setex(self, key: str, ttl_s: int, value: Any) -> None:
        self._data[key] = value

    async def exists(self, key: str) -> bool:
        return key in self._data

    async def write_externally_governed(self, key: str, value: Any) -> None:
        self._data[key] = value

    async def delete_if_equals(self, key: str, expected: bytes) -> bool:
        # 进程内字典：方法体内没有 await，比对与删除之间不会被别的协程插入，
        # 因而天然满足端口要求的原子性，不需要额外的锁。
        if self._data.get(key) != expected:
            return False
        del self._data[key]
        return True

    async def mget(self, keys: list) -> list:
        return [self._data.get(k) for k in keys]

    def scan(self, match: str, *, count: int = 100):  # noqa: ANN201
        if not match.endswith("*"):
            raise NotImplementedError(f"本实现只支持尾部通配，实得 {match!r}")
        prefix = match[:-1]

        async def _iter():
            for key in list(self._data):
                if key.startswith(prefix):
                    yield key.encode("utf-8")

        return _iter()

    async def aclose(self) -> None:
        """无底层连接可释放——空实现是「确实没事可做」，不是登记态桩。"""


def _build_session_store(decryptor: Any = None) -> Any:
    """接共享存储。未配置即返回空。

    **未配置不是错误**：那表示宿主没有共享存储，会话上下文写侧随之静默跳过，
    南向读到空上下文并走既有兜底。混部验证才需要它——两侧要看见同一批键。

    **凭据解密按机制分路**：口令作为**可分离字段**交给工厂的两条路径（集群 config、
    存量 `.env` 单机 config）都经注入的 `decryptor` 按 `REDIS_PASSWORD` 场景解密——与
    状态缓存装配（`cache_wiring`）、上游 `RedisConnectionAssembler.buildRedisUrl`
    （先解密再拼串）同一套解密接缝。只有宿主给整条 `RUNTIME_REDIS_URL` 那条口令**内联在
    连接串里**、无可分离字段，凭据由宿主在串内自备（§13：runtime 不自持解密能力，装配方
    填入已解密值）。`decryptor` 缺省为透传，明文宿主行为逐字不变。
    """
    url = os.environ.get("RUNTIME_REDIS_URL")
    nodes = [x.strip() for x in os.environ.get("RUNTIME_REDIS_NODES", "").split(",") if x.strip()]
    standalone_env: "dict | None" = None
    if not url and not nodes:
        # **回退到存量的 `REDIS_*`**（2026-09-11 补）。
        #
        # 手册对升级方的承诺是「`.env` 原样保留」，而存量的 `.env` 里只有
        # `REDIS_HOST`／`REDIS_PORT`／`REDIS_DB`，不会有 `RUNTIME_REDIS_URL`。
        # 不回退的后果是**共享会话键整批不写**：独立验收实测本版没有写出存量的
        # `session:{conv}:request` 与 `session:{conv}:a2a_task_id`，
        # 而本函数自己的说明写着「混部验证才需要它——两侧要看见同一批键」,
        # 灰度期存量与本版并存正是那个场景。
        #
        # **口令是可分离字段、走工厂 + 解密器**：存量 `.env` 的 `REDIS_PASSWORD` 由环境桥
        # 归一成 `encrypted_password`（可分离字段），下面按 standalone config 交给工厂，口令
        # 随之经注入的解密器解密——对齐上游 `RedisConnectionAssembler.buildRedisUrl`「先解密
        # 再拼串」；未注入解密器即透传（宿主写的就是明文，与存量逐字一致）。此前这里拼 URL、
        # 口令内联，解密接缝够不着：配了密文+解密器时共享会话快照静默写不进（REST 仍回 200）。
        from agent_runtime.bootstrap.legacy_compat import env_bridge

        standalone = (env_bridge.cache_settings() or {}).get("standalone") or {}
        if standalone.get("host"):
            standalone_env = standalone
    if not url and not nodes and standalone_env is None:
        return None

    from agent_runtime.adapters.outbound.cache_redis.factory import (
        CacheConfig,
        ClusterConfig,
        StandaloneConfig,
        build_cache_store,
    )
    from agent_runtime.adapters.outbound.session.shared_keys import SharedSessionStore

    # **经工厂装配，不直接构造实现类**：此前直接 new / 拿连接串 new 单机实现，绕开了工厂，
    # 于是韧性包装（有界重试与退避）、启动策略日志、端点类型选择、**口令解密**在真实部署里
    # 都不生效——这些能力全实现于工厂之内，口令解密只作用在工厂的 `encrypted_password` 字段上。
    if nodes:
        # 集群形态由工厂自建客户端（口令与超时随之走工厂的脱敏与统一超时）。
        # **口令是可分离字段，经注入的解密器按 `REDIS_PASSWORD` 场景解密**——与状态缓存
        # 装配（`cache_wiring`）、上游 `RedisConnectionAssembler` 同一接缝；未注入即透传。
        config = CacheConfig(
            endpoint_type="cluster",
            cluster=ClusterConfig(
                nodes=nodes,
                encrypted_password=SecretValue(os.environ.get("RUNTIME_REDIS_PASSWORD", "")),
            ),
        )
        return SharedSessionStore(build_cache_store(config, decryptor=decryptor))

    if standalone_env is not None:
        # 存量 `.env` 单机：口令作为可分离字段交给工厂，随之经解密器解密（同集群路径、
        # 对齐上游先解密再连接）。走工厂还一并拿到韧性包装与统一超时。
        config = CacheConfig(
            endpoint_type="standalone",
            standalone=StandaloneConfig(
                host=standalone_env["host"],
                port=standalone_env.get("port", 6379),
                database=standalone_env.get("database", 0),
                encrypted_password=SecretValue(standalone_env.get("encrypted_password") or ""),
            ),
        )
        return SharedSessionStore(build_cache_store(config, decryptor=decryptor))

    # 宿主给整条 `RUNTIME_REDIS_URL`：口令内联在串里、无可分离字段，工厂的解密接缝够不着，
    # 凭据由宿主在串内自备（§13）。这是唯一保留的「串内自备」边界。
    import redis.asyncio as aioredis

    # `url` 可能为空（未配置）——**不把空值交给客户端工厂**：它会在连接时
    # 才抛，错因指向网络而不是配置缺失。
    if not url:
        raise RuntimeError("未配置 Redis 连接串，也未配置集群节点——共享会话存储无法装配")
    return SharedSessionStore(build_cache_store(CacheConfig(), client=aioredis.from_url(url)))


# ── 装配 ────────────────────────────────────────────────────────


#: `skill_hub` 子树的环境变量前缀。**由配置命名空间推出**，与配置文件里的键
#: `openjiuwen.service.skill_hub.*` 一一对应（`bootstrap/config/loader.py` 的
#: `DEFAULT_ENV_PREFIX`）。不另起一套简写：同一件事有两个名字时，照文档配的人
#: 和照代码配的人会配到不同的地方去，而两边都不报错。
_SKILL_HUB_ENV_PREFIX = "OPENJIUWEN__SERVICE__SKILL_HUB"

#: 可选的配置文件路径。**配置文件与环境变量都要能用**：前者是基线（进版本库、
#: 可评审），后者是部署时最后一道调整手段，环境变量覆盖文件（加载器定的合并顺序）。
#: 此前本宿主只认环境变量，部署方把值写进配置文件时一项都不生效且不报错。
_CONFIG_FILE = os.environ.get("OPENJIUWEN__SERVICE__CONFIG_FILE", "").strip()


def _skill_hub_env(name: str, default: str = "") -> str:
    """读一个 `skill_hub` 配置项的原始环境变量值。

    **只用于绑定之前的开关判定**（`enabled`）——其余字段一律交给配置加载器绑，
    见 `_build_skill_hub_coordinator`。
    """
    return os.environ.get(f"{_SKILL_HUB_ENV_PREFIX}__{name}", default).strip()


def _build_skill_hub_coordinator() -> Any:
    """按环境变量装 Skill Hub 取材协调器；**未启用即返回空**。

    形态与共享存储那一节同构：宿主读环境、构造配置对象、经工厂装配，不直接构造实现类。

    **三样东西由本处（组合根）给，工厂不自己去拿**：

    | 给什么 | 为什么不在工厂里拿 |
    |---|---|
    | 移交实现 | 工厂落在 Skill Hub 子包，跨包构造框架子包的件会踩同层横向依赖（详设 §3.3） |
    | 凭据解密实现 | 它在基座，而适配层不得反向依赖基座 |
    | 已发现的扩展条目 | 同上 |

    这三样都在基座或另一个适配子包里，而组合根本就是允许同时看见它们的那一层。
    """
    from agent_runtime.ports.skill_hub import SkillHubConfig

    # **先绑配置，再判开关，最后才导入实现件**。三步的顺序各有理由：
    #
    # | 步 | 为什么在这个位置 |
    # |---|---|
    # | 绑配置 | 交给加载器，不逐字段手抄——手抄读不到配置文件，且 `fetch`/`retry` 两组嵌套字段在手抄里根本不出现 |
    # | 判开关 | 必须在绑定**之后**：判在前面时读的只有环境变量，配置文件里的 `enabled` 会被直接挡掉 |
    # | 导入实现件 | 必须在判开关**之后**：未启用时不该为它付导入代价。省下的是 `agentcore.skill_install` 与 `bootstrap.discovery` 两个——`skillhub` 包本身由 `_build_handler` 无条件导入，不在省下的那部分里 |
    #
    # 工厂自己也判 `enabled`（`adapters/outbound/skillhub/factory.py` 的 `build_skill_hub_coordinator`），
    # 本处这一判**不是为了正确性，是为了不导入**——删掉它行为一字不变，只是白导入三个模块。
    sources = (ConfigSource(SourceKind.FILE, _CONFIG_FILE),) if _CONFIG_FILE else ()
    config = ConfigLoader(env_prefix=_SKILL_HUB_ENV_PREFIX).load(SkillHubConfig, sources=sources)
    if not config.enabled:
        # **未配置即整条链路不装配**——不是「装一个关掉的」。行为与没有本特性时逐字相同。
        return None

    from agent_runtime.adapters.outbound.agentcore.skill_install import (
        AgentCoreSkillInstaller,
    )
    from agent_runtime.adapters.outbound.skillhub import (
        SKILL_HUB_PROVIDER_EXTENSION_POINT,
        build_skill_hub_coordinator,
    )
    from agent_runtime.bootstrap.config.loader import resolve_decryptor
    from agent_runtime.bootstrap.discovery import ExtensionDiscoverer

    return build_skill_hub_coordinator(
        config,
        installer=AgentCoreSkillInstaller(),
        decryptor=resolve_decryptor(
            os.environ.get("OPENJIUWEN__SERVICE__CREDENTIAL__DECRYPTOR", "")
        ),
        discovered=ExtensionDiscoverer().discover(SKILL_HUB_PROVIDER_EXTENSION_POINT),
    )


def _build_handler(inner: Any = None) -> Any:
    """装出执行处理器，并按配置决定要不要在它外面套一层 Skill Hub 代理。

    **套不套在这一处决定，不在处理器实现里**：装饰是加一层，不是替换——内层是谁、
    怎么执行，套之前套之后完全一样。未启用时 `wrap_with_skill_hub` 原样返回内层，
    对象图与没有本特性时逐字相同（详设 §11.2 新增面表第三行）。
    """
    from agent_runtime.adapters.outbound.skillhub import wrap_with_skill_hub

    # **注入的处理器优先**：兼容入口把存量宿主 Agent 装成处理器交进来，其余装配
    # （共享存储、配置、协议入口、Skill Hub 装饰）与两档内建后端逐字相同。
    if inner is not None:
        pass
    elif BACKEND == "agentcore":
        inner = _build_agentcore_handler()
    elif BACKEND != "fixture":
        raise ValueError(f"RUNTIME_BACKEND 取值须为 fixture 或 agentcore，收到 {BACKEND!r}")
    else:
        inner = _FixtureHandler()
    return wrap_with_skill_hub(inner, _build_skill_hub_coordinator())


def create_app(*, handler: Any = None) -> FastAPI:
    """把两个入口拼成一个进程。

    `handler` 给定时替换内建后端——兼容入口据此把存量宿主 Agent 装进来；
    不给则按 `RUNTIME_BACKEND` 选内建两档。其余装配不随之改变。

    **自定义 REST 应用作为外壳、标准协议应用作为子应用挂载**：存量的对外形态
    就是这样——两条入口同一进程同一端口，调用方按路径区分。拆成两个进程会
    改变调用方的连接目标，那是对外可观察的变化。
    """
    handler = _build_handler(handler)

    # **标准协议应用作为主应用，自定义 REST 路由并入它**——不是反过来。
    #
    # 曾用过反过来的形态（REST 应用为主、协议应用当子应用挂到 `/a2a`），
    # 它有两处会静默失效，都是实测撞出来的：
    #
    # | 失效 | 表现 |
    # |---|---|
    # | 站点根的两条卡片端点被挂载前缀叠加 | 站点根 404，而进程内判据全绿 |
    # | 无尾斜杠的协议路径不注册 | `POST /a2a` 回 307 而非直接承载 |
    #
    # 二者的根因相同：runtime 只有在自己持有挂载前缀时才知道该往哪注册。
    # 把前缀交回给它，两处随之自愈，宿主也不必再替它补注册（H-SERVE-8 因此不适用于本装配）。
    # 状态缓存的装配读的是同一份配置文件（`OPENJIUWEN__SERVICE__CONFIG_FILE`）。
    # 未配置该段时两者皆空，下面按空值退回进程内实现。
    config_sources = (ConfigSource(SourceKind.FILE, _CONFIG_FILE),) if _CONFIG_FILE else ()
    # **取三元组形态**：第三样是 Task 快照数据库档的初始化钩子。该档默认关，钩子为空，
    # 本装置与此前逐字一致；配置里把 `runtime_db.runtime_db_enabled` 打开时钩子非空，
    # 必须挂进下面的 `init_hooks`——那一档要在启动期连库建表，漏挂即在首次使用时报错。
    cache_task_store, cache_client, task_store_init = build_a2a_stores_with_init(
        config_sources, pending_closes=_PENDING_CLOSES
    )
    #: **缓存客户端也是本宿主拿到的，本宿主关**：默认实现、入口点发现的插件都持有连接池。
    #: 关停钩子按注册的逆序执行，它排在最前、最后被关——回调、远端编排关停时可能还要用它。
    #: **从拿到它这一行起就归本宿主**：其后装配任一步失败（读配置、解密器、会话存储、并发组件、回调两件、
    #: 远端编排）都在下面的 except 里当场收回它与已开出的回调客户端，再把原错误抛出。
    cache_close = getattr(cache_client, "aclose", None)
    push_close = None
    try:
        # **整份运行时配置交给组合根**。不传就是不读配置——SDK 嵌在宿主进程里，
        # 去哪找配置文件由宿主决定；本装置的决定是「配了 `OPENJIUWEN__SERVICE__CONFIG_FILE`
        # 就读它，没配就一份都不读」。
        #
        # 缺这一行时，配置类有、加载器有、判据也验了解析，**而没有任何装配路径去读它**：
        # 宿主照文档写一份配置文件，一个字都不生效，且不报错、不告警。
        runtime_config = ConfigLoader().load(RuntimeConfig, sources=config_sources)
        # **存量 `MAX_CALL_DEPTH` 在本版配置没写深度上限时补上**（与上面 Redis 地址的存量回退同一类兼容，
        # 规则与优先级见 `env_bridge.with_legacy_call_depth`）。存量 `MAX_CONCURRENT_SUB_AGENTS` 不承接、
        # 设了会告警（语义不同，见 `env_bridge.NOT_ADOPTED`）。
        from agent_runtime.bootstrap.legacy_compat import env_bridge  # noqa: PLC0415

        runtime_config = env_bridge.with_legacy_call_depth(runtime_config, config_sources)

        # **凭据解密器按配置选取**。未配置即内建透传；配了名字却发现不到就在这里抛，
        # 不回落——回落到透传会让宿主以为密文已解密，而实际把密文原样传给下游连接，
        # 表现为运行期认证失败，排查时不会有人想到解密器压根没装上。
        #
        # **接返回值喂给共享会话存储**：`_build_session_store` 在 `create_a2a_app` 之外，
        # 它那条集群路径的 Redis 口令要经同一个解密器——否则协议侧口令解密、共享会话侧
        # 不解密，同一宿主两套口令语义，与上游「所有 Redis 连接都解密」不一致。
        # 状态缓存装配（前面 `build_a2a_stores_with_init` 经 `cache_wiring`）已按同一份配置
        # 解过一次给缓存客户端用；两处解出的是同一实现，重复解析幂等。启动期这一次仍承担
        # fail-fast：配了解密器名却发现不到就在这里抛，不回落到透传（否则密文被当明文
        # 传给下游连接，运行期才认证失败）。
        decryptor = resolve_credential_decryptor(runtime_config)
        session_store = _build_session_store(decryptor=decryptor)

        # **任务级并发按配置装配**（Feat-DFX-002b 准入控制与活跃任务查询，权威 §1.3 能力对齐矩阵第一行）。
        # 此前两个组件在仓内零构造点、配置根里也没有 `concurrency` 段——部署方按权威写
        # `openjiuwen.service.concurrency.max-concurrent-tasks` 一个字都不生效且不报错。
        #
        # **不配 `concurrency` 段就一件都不建**（返回一对空值）：那对齐上游的
        # 「ext 模块未加载」降级路径，也让本装置的默认形态（契约档、零配置升级）
        # 与没有本特性时逐字相同——中间件不挂载，热路径一次 Redis 往返都不发生。
        # 判定在 `build_task_concurrency` 里，理由见其模块文档「两个开关」。
        #
        # **共用协议入口那一个 Redis 客户端**：并发计数器与状态缓存是同一个 Redis 接入的
        # 两种用法，另建一个会开出第二套连接池，而配置里只描述了一套。
        #
        # **拿到的这一对实例要同时喂给两条入口**，不是各建一对——各自持有会让
        # 「整实例一个上限」退化成「每条入口各一个上限」（两处形参的 docstring 都写着）。
        admission, active_task_query = build_task_concurrency(runtime_config, cache_client)

        # **终态回调的出站两件按配置装配**。默认关；打开且有共享存储时才装。
        # 这一对是 `push_config_store`／`push_sender` 两个形参的**唯一生产构造点**——
        # 此前没有任何地方构造它们，于是配置里即便打开也没有任何效果。
        push_config_store, push_sender, push_close = _build_push_notification_pair(
            runtime_config, cache_client, ttl=build_task_store_ttl(config_sources)
        )
        # **远端编排按配置装配**：`openjiuwen.service.a2a.remote_invocation.endpoints`
        # 非空时才装。这一对是 `batch_runner` 形参的**唯一生产构造点**——
        # 此前参考宿主不传它，于是两条入口上任何远端委派都返
        # `REMOTE_ORCHESTRATION_NOT_CONFIGURED`，而配置根里根本没有声明端点的地方。
        #
        # **构件同步拿到、目录异步就位**：装配点要在启动期逐个端点拉卡片（网络往返），
        # 而本工厂在构造期就要求执行器就位。取「同步构件 + 异步初始化钩子」，
        # 形态照 `build_a2a_stores_with_init`，理由见详设 §3.4.6。
        #
        # httpx 客户端的**生命周期归本宿主**：组合根嵌在宿主进程里，谁开谁关是宿主的决定。
        remote_batch_runner, remote_init, remote_close = _build_remote_orchestration(
            runtime_config,
            cache_task_store,
            session_store,
            handler=handler,
            decryptor=decryptor,
        )
    except BaseException:
        _close_clients_now(push_close, cache_close)
        raise
    _closers = (remote_close, push_close, cache_close)

    #: 组合根失败时两个客户端都当场收回（`_call_closing_on_failure`）。
    built_app = _call_closing_on_failure(_closers, create_a2a_app,
        handler,
        name=AGENT_ID,
        description="agent runtime 黑盒验证装配",
        version="1.0.0",
        url=SELF_URL,
        session_store=session_store,
        # 远端编排的批次执行器。未配置端点时为 None——组合根对空值的既有语义是
        # 「未装配」，此时远端委派报可见错误而不是静默吞掉（详设 §3.4.5）。
        batch_runner=remote_batch_runner,
        mount_path="/a2a",
        # **状态缓存按配置装配**：配置文件里出现 `openjiuwen.service.middleware` 段
        # 就用 Redis 支持的 TaskStore 与回调判重存储，缺席则退回下面的进程内实现。
        #
        # 这一行是配置模型的**唯一生产消费点**。此前它不存在，于是按详设 §6 写一份
        # 配置文件不会让 Redis 接入生效——工厂在仓内零生产调用方，配置是死配置。
        # 上游没有这个缺口：Spring 的条件装配替宿主拼好了这条链。
        config=runtime_config,
        task_store=cache_task_store,
        # **批二（trajectory.link.*）的 Redis 通道**：不配 Redis 时批二保持关闭
        # （装配层 WARN 降级）；配了却卡在这里不传，`trajectory.link.enabled=true`
        # 就成了死配置——配置模型里有而没有任何装配路径去读它。
        redis=cache_client,
        # 回调接收入口是**条件注册**：不注入判重存储就不建路由，因为无幂等的回调接收
        # 会在重试时重复回灌。装置注入一个进程内实现，使该端点在黑盒下可被验证——
        # 不注入的话它恒 404，而「没配这个能力」与「能力做丢了」两种情形读数相同。
        #
        # 配了 Redis 就用它——回调判重跨实例才成立：多副本部署下，
        # 重试打到另一个实例时进程内的判重表是空的，重复回灌照样发生。
        # 终态回调的**出站**两件：注册配置的存储与真正发 HTTP 的投递件。
        # 两者同时注入、配置开关打开、且回灌通路在场，Card 上的 `pushNotifications` 能力位才为真
        # （`create_a2a_app` 的 `push_capability_enabled`）——只注一件是「声明了但投不出」。
        # 回灌通路即远端批次执行件（上面的 `remote_batch_runner`）：配置了远端端点才注入，
        # 不配时开关打开后能力位仍为假。
        push_config_store=push_config_store,
        push_sender=push_sender,
        push_callback_cache=cache_client or _InProcessCallbackCache(),
        # 未配令牌时为空，回调入口一律拒绝——与生产默认一致。
        push_callback_authorizer=_build_callback_authorizer(),
        # 贯通档须在处理器启动前注册工作流；契约档无钩子。
        # **不接这一条，贯通档会在首次调用时取到空的工作流实例**——
        # 而那时的错误信息不指向「工作流没注册」。
        # Task 快照数据库档的初始化钩子并入同一序列（默认关时它是空的，序列不变）。
        # **排在工作流注册之前**：存储要先能用，处理器启动后才会有请求落到它上面。
        # **远端编排的初始化钩子必须挂在这里**：没挂时目录是空的，
        # 而那个表现（远端一直不可达）会把排查方向指向网络，不会指向装配。
        # 装配层为此在未初始化时抛 `RemoteWiringNotInitialized`（详设 §3.4.6）。
        init_hooks=(
            tuple(h for h in (task_store_init, remote_init) if h is not None)
            + ((_init_workflow,) if BACKEND == "agentcore" else ())
        ),
        # **本宿主自己开的客户端，自己关。** 装配层把关停钩子随本次装配一并透传给
        # 生命周期编排器；不交出来的话，`_build_remote_orchestration` 里那个
        # HTTP 客户端到进程退出都不会被主动关闭——注释声称了所有权而代码没兑现，
        # 社区评审 2026-09-18 指出的正是这一条。
        shutdown_hooks=tuple(h for h in (cache_close, remote_close, push_close) if h is not None),
        # 任务级准入闸与活跃任务跟踪器（Feat-DFX-002b）。**与下面 REST 路由传的是
        # 同一对实例**——协议入口的准入中间件只拦 `POST /a2a`
        #（`_admission_middleware_dispatch` 按 `mount_path` 过滤路径），REST 路由只拦
        # `/v1/*`，两条路径不重叠，同一对实例因此是「整实例一个上限」而不是双重扣减。
        admission=admission,
        active_task_query=active_task_query,
    )
    # 自定义 REST 路由并入同一应用：存量的对外形态就是两条入口同进程同端口，
    # 调用方按路径区分。拆成两个进程会改变调用方的连接目标，那是对外可观察的变化。
    #
    # **两条入口共用同一个编排器**：取协议入口工厂导出的那一个（宿主义务 H-SERVE-8 同类）。
    # 权威 `CL-d97028854c2a` 与 `CL-81951e981550` 要求自定义 REST 入口复用标准执行链路、
    # 不得形成私有执行路径或私有状态 owner。
    #
    # 此处曾另建一个，代价有两项：其一，批次执行件只装在协议入口那一侧，于是同一 handler
    # 同一输入在 REST 入口上任何远端委派都变成 `REMOTE_ORCHESTRATION_NOT_CONFIGURED`；
    # 其二，在途流登记表成了两份，REST 侧的流不进关停排水。共用之后两项同时消失。
    built_app.include_router(
        _call_closing_on_failure(_closers, build_rest_router,
            MobileBankChannel(),
            built_app.state.orchestrator,
            session_store=session_store,
            # **共用协议入口那一个任务存储**：REST 入口的续接状态因此落在标准 Task 上，
            # 与协议入口读写同一处（权威 `CL-81951e981550`）。不传则退回入口自持的登记表，
            # 两条入口的等待态互相看不见。
            task_store=built_app.state.task_store,
            # **与上面协议入口传的是同一对实例**，理由见那一处的注释与
            # `bootstrap/rest_app.py` 两个形参的 docstring。
            admission=admission,
            active_task_query=active_task_query,
        )
    )

    @built_app.get("/health")
    async def _health(success: str | None = None) -> Any:
        """健康检查。

        **响应体与存量逐字节一致**——存量的调用方（编排器、探活配置）按它判活，
        形态变了等于换了契约。`service` 位的取值取自存量的服务名，不是本装配的名字。
        """
        # **`?success=<x>` 原样回显那一路也要有**：存量
        # `.legacy-oracle/applications/a2a_service/app.py` 的
        # `health_check(success: str = None)` 给了这个参数就把该串原样返回。
        # 探活工装带上它时拿到的必须是同一种形态——此前只实现了默认那一路，
        # 而这段注释已经写着「与存量逐字节一致」。
        # 独立复核 2026-08-18 实测抓出（第七轮·对外兼容 V-3）。
        if success is not None:
            return success
        return {"status": "healthy", "service": "A2A Service"}

    # ── 探测端点：履行宿主义务 H-LIFE-1B ────────────────────────────
    #
    # **不改 `/health`，另起两条路由**。H-LIFE-1B（MUST）要的是「宿主把 runtime 的
    # 只读就绪视图接到自己的探测路由上」，它没有指定那条路由叫什么——而 `/health`
    # 的响应体锁在对外兼容面上，存量的调用方按 `{"status":"healthy",...}` 判活，
    # 把就绪态混进去等于改契约。两条要求因此不冲突，只是落在不同端点上。
    #
    # 语义分开也是探测本身的要求：存活失败该重启副本，就绪失败只该摘流量。
    # 混在一个端点上，降级启动的副本要么被反复重启、要么持续收流量，两种都错。

    @built_app.get("/livez")
    async def _livez() -> Any:
        """存活探测：进程还在不在。失败意味着该重启这个副本。"""
        alive = built_app.state.readiness.is_process_up()
        return JSONResponse(
            {"status": "up" if alive else "down"},
            status_code=200 if alive else 503,
        )

    @built_app.get("/readyz")
    async def _readyz() -> Any:
        """就绪探测：Agent 装载完没有。失败意味着该摘流量，但不该重启。

        **降级启动时这里返回 503**：进程活着但接不了活。没有这条路由时，
        那个状态在编排器眼里不可观测——`/health` 恒 healthy，流量照打，
        而副本一个都处理不了。这正是 H-LIFE-1B 的失效后果那一列写的形态。
        """
        ready = built_app.state.readiness.is_agent_loaded()
        return JSONResponse(
            {"status": "ready" if ready else "not-ready"},
            status_code=200 if ready else 503,
        )

    return built_app


app = create_app()
