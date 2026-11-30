# coding: utf-8

"""composition root：装配标准 A2A 入口（A2AAgentExecutor + a2a-sdk 路由 → FastAPI）。

洋葱最外层组装点（对齐存量 app.py：create_agent_card_routes + create_jsonrpc_routes →
mount /a2a）。Task 生命周期/队列由 a2a-sdk 的 DefaultRequestHandler + TaskStore 承载，
runtime 只注入 executor 桥接 + Card。默认 InMemoryTaskStore（对齐 Java 默认，无外部依赖）；
生产可注入 Redis 支撑的 TaskStore（消费 RuntimeRedisClient）。
"""
from __future__ import annotations

import json
import logging
import uuid
from functools import partial
from typing import Any, Optional, Sequence, cast

from a2a.server.routes.agent_card_routes import agent_card_to_dict
from a2a.server.tasks import TaskStore
from fastapi import FastAPI
from starlette.applications import Starlette
from starlette.middleware.base import BaseHTTPMiddleware
from starlette.responses import JSONResponse
from starlette.routing import Route

from agent_runtime.adapters.inbound.a2a.admission_lease import (
    LEASE_STATE_KEY,
    AdmissionLease,
    LeaseCarryingContextBuilder,
)
from agent_runtime.adapters.inbound.a2a.card import build_agent_card
from agent_runtime.adapters.inbound.a2a.message_size import MessageSizePrecheck
from agent_runtime.adapters.inbound.a2a.part_rules import guarded_jsonrpc_routes
from agent_runtime.adapters.inbound.a2a.push_receiver import (
    CallbackAuthorizer,
    CallbackRejected,
    PushCallbackReceiver,
)
from agent_runtime.adapters.inbound.a2a.wait_windows import (
    DEFAULT_CONSUME_WAIT_S,
    DEFAULT_EXECUTION_WAIT_S,
)
from agent_runtime.adapters.inbound.asgi_paths import route_path
from agent_runtime.adapters.inbound.rest.router import build_active_task_router
from agent_runtime.adapters.outbound.agentcore.response_metadata import (
    ResponseMetadataProvider,
    ResponseMetadataRequestDone,
    ResponseMetadataSessionHook,
)
from agent_runtime.bootstrap.config.guardrail_wiring import (
    attach_guardrail,
    build_guardrail_wiring,
    require_guardrail_orchestrator,
)
from agent_runtime.bootstrap.config.runtime_config import A2AAccessConfig, A2AConfig
from agent_runtime.bootstrap.contract_check import (
    ContractViolation,
    require,
    require_present,
)
from agent_runtime.bootstrap.errors import ExtensionLoadError
from agent_runtime.bootstrap.extension_wiring import resolve_extension
from agent_runtime.bootstrap.instance_assembly import (
    InstanceComponents,
    InstanceSpec,
    ProcessShared,
    _observed,  # noqa: F401  判据 test_bus_wiring 按 a2a_app._observed 取签名，随抽取留在本模块可见
    assemble_instance,
)
from agent_runtime.bootstrap.instance_assembly import (
    push_capability_enabled as _push_gate,
)
from agent_runtime.bootstrap.lifespan import (
    DEFAULT_DRAIN_GRACE_S,
    DEFAULT_INIT_FAIL_FAST,
    runtime_lifespan,
)
from agent_runtime.bootstrap.log_correlation import install_agent_identity
from agent_runtime.bootstrap.readiness import ReadinessView, RuntimeReadiness
from agent_runtime.ports.cache import RuntimeRedisClient
from agent_runtime.ports.handler import AgentHandler
from agent_runtime.ports.remote_batch import RemoteBatchRunner
from agent_runtime.ports.session import SessionRequestStore
from agent_runtime.ports.task_admission import ActiveTaskTracker, TaskAdmissionGate

_logger = logging.getLogger(__name__)

#: 站点根的卡片发现路径（权威 `CL-f88ad31930db`、`:63`，MUST）。
#: **不从协议库的常量取**：那是库的默认值，库改默认值时我方对外契约会跟着变，
#: 而契约由权威规格定、不由库定。写死在此处，库变更即由判据转红提示。
WELL_KNOWN_CARD_PATH = "/.well-known/agent-card.json"

#: 站点根的卡片发现兼容路径（权威 `CL-f88ad31930db`、`:35`，MUST）。
WELL_KNOWN_CARD_ALIAS_PATH = "/.well-known/agent.json"


def _skill_fields(spec: Any) -> dict[str, Any]:
    """一条技能配置转成卡片侧吃的字段表，**空值不写进去**。

    键名按卡片侧的白名单（`adapters/inbound/a2a/card.py` 的 `_SKILL_KEYS`，
    逐字对齐上游的 `SkillProperties`）：两侧用同一份字段面，配置里拼错的键
    在卡片构造处当场报，不会静默落进卡片。

    **提成具名函数而不是内联推导式**：内联时那条 `for` 子句要跨七行，
    上游 CodeCheck 判「推导式子句跨行」。
    """
    fields = (
        ("id", spec.id),
        ("name", spec.name),
        ("description", spec.description),
        ("tags", list(spec.tags)),
        ("examples", list(spec.examples)),
        ("inputModes", list(spec.input_modes)),
        ("outputModes", list(spec.output_modes)),
    )
    return {key: value for key, value in fields if value}


_logger = logging.getLogger(__name__)


#: 会创建新任务的 JSON-RPC 方法名（Feat-DFX-002b 准入控制）。只认这两个，取自本仓装配用的
#: `a2a.server.routes.create_jsonrpc_routes`（`jsonrpc_dispatcher.py` 的 `METHOD_TO_MODEL`），
#: 不含本仓未引入的 `a2a.compat.v0_3` 小写斜杠命名。`GetTask`/`CancelTask`/`SubscribeToTask`
#: 等其余方法不创建新任务，不占额度。
#: 与 `part_rules.PART_BEARING_METHODS` 取值相同是巧合，不合并、不加一致性约束：本表问
#: 「哪些方法会创建新任务、因而要占额度」，那张表问「哪些方法会携带 Part、因而要校验」。
#: 协议若新增「携带 Part 但不创建任务」的方法，二者就该分叉。沿革见台账 NAR-0530。
_TASK_CREATING_METHODS = frozenset({"SendMessage", "SendStreamingMessage"})


async def _release_if_unadopted_after_bytes(body_iterator, lease: AdmissionLease):
    """包一层「响应体真正发完才走兜底归还」（Feat-DFX-002b 准入控制），
    与自定义 REST 入口的 `_release_after` 同一个判断：`finally` 覆盖正常
    耗尽、内部异常、客户端提前断开三种收尾方式。

    **兜底只覆盖没走到执行器的请求**（详设 §4.5 第 4 点）：租约被接管后
    由执行器在任务执行结束时归还，响应是否结束与额度无关——这正是本
    变更修掉的基线缺陷（`returnImmediately` 下响应先返回、任务在后台
    继续，额度不能随响应还）。接管、兜底、并发归还的裁决全部在租约状态
    机里（`admission_lease.AdmissionLease`），这里不重复判断。
    """
    try:
        async for chunk in body_iterator:
            yield chunk
    finally:
        await lease.release_if_unadopted()


async def admit_task_creating_request(
    admission: Optional[TaskAdmissionGate],
    tracker: Optional[ActiveTaskTracker],
    *, diagnostic_id: str, request_id: Any, invoke,
    scope_state: Optional[dict] = None,
):
    """可复用的任务创建准入包装（Feat-Func-037b §4.4.2；§2.3.2）。

    与单实例 `/a2a` 的准入中间件（`_admission_middleware_dispatch`）**同一套租约语义**
    （Feat-DFX-002b §4.5）：获取槽位后建租约、放进请求作用域（`scope_state`，键
    `LEASE_STATE_KEY`），由执行器在任务执行结束时接管并归还；没被接管（执行器没跑到、
    或分发端点没带租约上下文构造件）才由这里兜底归还。拒绝体、诊断日志与中间件逐字同形。

    与中间件的一处不同：这里是路由端点直接拿协议库分发器的原始响应——非流式
    （`SendMessage`）是不带迭代器的 JSON 响应，得到响应后立即兜底；流式
    （`SendStreamingMessage`）是事件流响应，替换其 `body_iterator` 在耗尽时兜底。
    兜底只对未被接管的租约生效，接管与兜底的裁决在租约状态机里。

    `invoke` 是产出下游响应的协程函数。`request_id` 仅用于拒绝体回显（取请求的
    JSON-RPC `id`），与 `diagnostic_id`（`try_acquire` 与日志用的任务/会话标识）分开。
    """
    acquired = None
    if admission is not None:
        acquired = await admission.try_acquire(diagnostic_id)
        if acquired is None:
            try:
                current_active = await admission.current_count()
            except Exception:  # noqa: BLE001 —— 诊断读失败不能碰已确定的拒绝
                current_active = "unknown"
            _logger.warning(
                "[CONCURRENCY] task_rejected conversationId=%s currentActive=%s "
                "maxConcurrent=%s reason=\"limit_reached\"",
                diagnostic_id, current_active,
                admission.max_concurrent_tasks,
            )
            return JSONResponse(
                status_code=503,
                content={
                    "jsonrpc": "2.0",
                    "id": request_id,
                    "error": {
                        "code": -32603,
                        "message": "Agent Runtime is temporarily unavailable",
                        "data": {"businessCode": "CONCURRENCY_LIMIT_REACHED"},
                    },
                },
            )

    tracking_id: str = acquired if acquired is not None else uuid.uuid4().hex
    lease = AdmissionLease(
        admission, acquired, tracking_id, diagnostic_id, tracker,
        log=_logger,
    )
    if scope_state is not None:
        scope_state[LEASE_STATE_KEY] = lease

    try:
        if admission is not None:
            try:
                current_active = await admission.current_count()
            except Exception:  # noqa: BLE001 —— 诊断读失败不能碰已确定的准入
                current_active = "unknown"
            _logger.info(
                "[CONCURRENCY] task_admitted taskId=%s conversationId=%s "
                "currentActive=%s maxConcurrent=%s",
                diagnostic_id, diagnostic_id, current_active,
                admission.max_concurrent_tasks,
            )
        if tracker is not None:
            await tracker.on_task_working(
                tracking_id, task_id=diagnostic_id, conversation_id=diagnostic_id,
            )
        response = await invoke()
    except BaseException:  # noqa: BLE001  只清理、无条件重抛
        await lease.release_if_unadopted()
        raise

    body_iterator = getattr(response, "body_iterator", None)
    if body_iterator is not None:
        response.body_iterator = _release_if_unadopted_after_bytes(body_iterator, lease)
    else:
        await lease.release_if_unadopted()
    return response


def _admission_middleware_dispatch(
    mount_path: str, admission: Optional[TaskAdmissionGate],
    active_task_query: Optional[ActiveTaskTracker] = None,
):
    """构造准入闸中间件的 `dispatch` 闭包。

    **判定用的 `method` 字段来自请求体，不来自路径**——A2A 走 JSON-RPC，
    一条路径承载全部方法（含 `GetTask`/`CancelTask` 等不创建任务的方法），
    路径本身分不出"这次调用会不会新建任务"。

    **只窥探、不消费**：`await request.body()` 在 Starlette 的 `Request` 上会缓存
    读到的字节，下游（sdk 自己的路由）再次读取 body 时用的是同一份缓存，
    不会因为这里先读过一次就读到空。这是 `Request.body()`/`Request.stream()`
    的既定行为，`BaseHTTPMiddleware` 官方用例即按这个前提工作，不是本模块
    自己发明的技巧。

    **JSON 解析失败或非目标路径/方法时一律放行给下游**：本中间件不越权替 sdk
    做参数校验，"这是不是合法的 JSON-RPC 请求"由 sdk 自己的既有错误面处理。

    **`admission` 可以是 `None`**（Feat-DFX-002b 活跃任务查询，活跃任务登记与准入解耦
    之后新增的调用形态）：本中间件此时仍会被 `create_a2a_app` 挂上——挂载条件
    是"`admission` 或 `active_task_query` 至少有一个非空"，不再是单看 `admission`
    ——目的正是让"未配置准入闸/配置为不限制"的部署下，只要 `active_task_query`
    被注入，登记依旧发生（见下方 `dispatch` 内 `tracking_id` 的计算）。
    """
    normalized_mount = mount_path.rstrip("/")

    async def dispatch(request, call_next):
        # 去掉部署前缀再比挂载点（`route_path`）：按含前缀的 `url.path` 比，带前缀部署下准入整段被绕过。
        path = route_path(request.scope).rstrip("/")
        if request.method != "POST" or path != normalized_mount:
            return await call_next(request)
        raw = await request.body()
        try:
            payload = json.loads(raw)
        except (TypeError, ValueError):
            return await call_next(request)
        if not isinstance(payload, dict) or payload.get("method") not in _TASK_CREATING_METHODS:
            return await call_next(request)

        # 仅用于诊断标记（`RedisTaskAdmission.try_acquire` 的实际准入判定只看
        # 槽位池是否还有空位，不看这个值本身）——取请求里能拿到的任意标识，
        # 拿不到就用字面量，不为了凑一个"更真实"的值去解析 JSON-RPC 全部形态。
        params = payload.get("params") if isinstance(payload.get("params"), dict) else {}
        message = params.get("message") if isinstance(params.get("message"), dict) else {}
        diagnostic_id = str(
            message.get("taskId") or message.get("contextId") or payload.get("id") or "a2a-request"
        )
        acquired = None
        if admission is not None:
            acquired = await admission.try_acquire(diagnostic_id)
            if acquired is None:
                # 格式与级别照上位详设 §3.4 逐字：`task_rejected conversationId={}
                # currentActive={} maxConcurrent={} reason="limit_reached"`，级别 WARN；
                # 当前活跃数与配置上限是运维判断「是否该调上限」的依据。
                # 计数读是诊断动作：拒绝已由上方的 `try_acquire` 确定，这次读若失败
                # （如 Redis 瞬断）不得把已确定的 503 变成 500、丢掉拒绝信封与这条日志，
                # 失败时记 `unknown`。沿革见台账 NAR-0531。
                try:
                    current_active = await admission.current_count()
                except Exception:  # noqa: BLE001 —— 诊断读失败不能碰已确定的拒绝
                    current_active = "unknown"
                _logger.warning(
                    "[CONCURRENCY] task_rejected conversationId=%s currentActive=%s "
                    "maxConcurrent=%s reason=\"limit_reached\"",
                    diagnostic_id, current_active,
                    admission.max_concurrent_tasks,
                )
                return JSONResponse(
                    status_code=503,
                    content={
                        "jsonrpc": "2.0",
                        "id": payload.get("id"),
                        # **逐字对齐 Java 核心 `84cc33d6`**：`-32603`、
                        # `A2AAgentExecutor.ADMISSION_REJECTED_MESSAGE`、
                        # `businessCode` 落在 JSON-RPC 标准的 `error.data`（详设 §4.4）。
                        # `A2aJsonRpcProtocol.relocateBusinessCodeDetails` 把 Java 序列化出的
                        # `error.details` 搬到 `data`；本侧直接写在 `data` 下，对外键名一致。
                        "error": {
                            "code": -32603,
                            "message": "Agent Runtime is temporarily unavailable",
                            "data": {"businessCode": "CONCURRENCY_LIMIT_REACHED"},
                        },
                    },
                )

        # **不变量：走到这一行时 `acquired is None ⇔ admission is None`**——
        # `admission` 非空但被拒绝的请求已经在上面 503 提前返回，不会到这里。
        #
        # 活跃任务登记用的 `correlation_id`（Feat-DFX-002b 活跃任务查询）：`admission` 给出
        # 占用凭据就用它，否则（`admission` 未配置或配置为"不限制"）只要
        # `active_task_query` 被注入就现场生成一个全局唯一的 `uuid4` 兜底——
        # 不能用任何可能被复用的确定性值，理由见 `AdmissionLease` docstring
        # 记录的 correlation_id 复用竞态。登记从此只取决于 `active_task_query`
        # 是否注入，与 `admission` 是否存在解耦。
        tracking_id: str = acquired if acquired is not None else uuid.uuid4().hex
        # 租约在 `try_acquire` 成功后立即构造（其间无 `await`），其后任何一步
        # 失败（登记抛错、诊断读抛错、被取消）都由下方 `except BaseException`
        # 经 `release_if_unadopted` 归还（详设 §4.5 第 2 点）；放进请求作用域，
        # 由调用上下文构造件（`LeaseCarryingContextBuilder`）带给执行器。
        lease = AdmissionLease(
            admission, acquired, tracking_id, diagnostic_id, active_task_query,
            log=_logger,
        )
        request.scope.setdefault("state", {})[LEASE_STATE_KEY] = lease

        # 保护段：`try_acquire` 成功之后，`on_task_working`、`task_admitted` 日志的计数读与
        # `call_next(request)` 任一处抛出或被取消，都会越过本 `dispatch`，下方兜底归还的
        # 包装执行不到，已占用的准入槽位泄漏到 TTL 过期。故从 acquire 到响应构造之间的
        # 整段纳入 `try`，异常与取消都先释放槽位。`try_acquire` 成功之后到这段 `try` 之间
        # 不得再插入任何 `await`。
        #
        # 捕获 `BaseException` 而非 `Exception`：客户端在这段窗口内断连时，事件循环注入的
        # `asyncio.CancelledError` 是 `BaseException` 子类（与自定义 REST 入口 `handle()`
        # 同一理由）。`except` 只做资源清理，随即无条件重新抛出，不改变异常本身、不吞任何
        # 故障。沿革见台账 NAR-0532。
        try:
            if admission is not None:
                # 上位详设 §3.4：「每次准入/拒绝/释放均记录，**不因未达上限而跳过**」，
                # 本条级别 INFO，使负载的上涨过程可见，而不只在拒绝时可见。
                # 计数读是诊断动作：失败时记 `unknown`，不碰主流程。沿革见台账 NAR-0533。
                try:
                    current_active = await admission.current_count()
                except Exception:  # noqa: BLE001 —— 诊断读失败不能碰已确定的准入
                    current_active = "unknown"
                _logger.info(
                    "[CONCURRENCY] task_admitted taskId=%s conversationId=%s "
                    "currentActive=%s maxConcurrent=%s",
                    diagnostic_id, diagnostic_id, current_active,
                    admission.max_concurrent_tasks,
                )
            if active_task_query is not None:
                await active_task_query.on_task_working(
                    tracking_id, task_id=diagnostic_id, conversation_id=diagnostic_id,
                )
            response = await call_next(request)
        except BaseException:  # noqa: BLE001  只清理、无条件重抛，见上方说明
            await lease.release_if_unadopted()
            raise
        # `call_next` 的返回值内部统一是 Starlette 的 `_StreamingResponse`
        # （`starlette/middleware/base.py`），无论下游产出的原始响应是不是流式，
        # 都带 `body_iterator` 属性——不需要按类型分支，统一包一层即可。
        response.body_iterator = _release_if_unadopted_after_bytes(
            response.body_iterator, lease,
        )
        return response

    return dispatch


def _attach_trajectory(handler: AgentHandler, config: Optional[Any]) -> Any:
    """按配置装配批一轨迹并经处理器的 `set_trajectory` 注入；没有注入口的记警告。返回装配物或空。"""
    from agent_runtime.bootstrap.trajectory import maybe_assemble  # noqa: PLC0415

    _trajectory = maybe_assemble(config)
    if _trajectory is not None:
        _setter = getattr(handler, "set_trajectory", None)
        if callable(_setter):
            _setter(_trajectory)
        else:
            _logger.warning(
                "OTel 已装配但 handler 无 set_trajectory 入口（%s）——框架内轨迹（chain/llm/tool）不生效",
                type(handler).__name__,
            )
    return _trajectory


def _install_response_metadata_provider(
    handler: AgentHandler,
    config: Optional[Any],
    response_metadata_provider: Optional[ResponseMetadataProvider],
    _trajectory: Any,
) -> None:
    """选定响应元数据提供者、装配期校验后经处理器注入（Feat-Func-001b §6.3）。"""
    # 优先级：显式参数 > 扩展点按配置选取 > 无。
    # 选定后经 handler 的 `set_response_metadata_provider` 探测注入（手法同轨迹注入口），
    # 注入前用 `require` 校验、装配期核对两个可选钩子。
    # 装配期校验失败（未知实现名、缺失方法、钩子签名错误）→ 清理已建轨迹资源后重抛，
    # 不泄漏 OTel exporter（`_trajectory.shutdown` 的正常挂点是 `create_a2a_app` 随后装配的 lifespan
    # 关停钩子，失败时尚未建 app，那个挂点不可达）。
    _resp_meta_provider: ResponseMetadataProvider | None = response_metadata_provider
    try:
        if _resp_meta_provider is None:
            _resolved = resolve_extension(config, "response_metadata_provider")
            # **配置指定了实现名但解析为空即装配失败**（lead-ruling-6）：
            # `resolve_extension` 对「未配置」返回空、对「指定了名字却找不到」抛出，
            # 但对「实现加载出来是空值」也返回空——调用点自己核对：配置里有 `impl`
            # 而解析结果为空 → 装配期失败（响应元数据能力无警告失效）。
            _impl_name = ""
            try:
                _ext = getattr(config, "extensions", None)
                _rm_section = _ext.get("response_metadata_provider") if _ext is not None else None
                _impl_name = getattr(_rm_section, "impl", "") if _rm_section is not None else ""
            except Exception:  # noqa: BLE001  配置结构异常按未配置处理
                pass
            if _impl_name and _resolved is None:
                raise ExtensionLoadError(
                    f"响应元数据扩展点 response_metadata_provider 配置了实现 "
                    f"{_impl_name!r} 但加载结果为空——响应元数据能力失效，装配失败"
                )
            # 扩展点解析返回 `object`，由下方 `require` 校验其类型；此处 cast 仅为 mypy 收窄。
            _resp_meta_provider = cast(ResponseMetadataProvider, _resolved) if _resolved is not None else None
        if _resp_meta_provider is not None:
            require(
                _resp_meta_provider, ResponseMetadataProvider, param="response_metadata_provider"
            )
            # 可选钩子装配期核对：存在才用 require 核对其形参（少一个参数装配期即失败，
            # 而不是每个请求都 TypeError）；方法名拼错无法被发现，故记信息级日志写明是否识别。
            if getattr(_resp_meta_provider, "on_session_ready", None) is not None:
                require(_resp_meta_provider, ResponseMetadataSessionHook, param="on_session_ready")
                _logger.info("响应元数据提供者：执行前钩子 on_session_ready 已识别")
            else:
                _logger.info("响应元数据提供者：执行前钩子 on_session_ready 未被识别")
            if getattr(_resp_meta_provider, "on_request_done", None) is not None:
                require(_resp_meta_provider, ResponseMetadataRequestDone, param="on_request_done")
                _logger.info("响应元数据提供者：收尾钩子 on_request_done 已识别")
            else:
                _logger.info("响应元数据提供者：收尾钩子 on_request_done 未被识别")
            _resp_meta_setter = getattr(handler, "set_response_metadata_provider", None)
            if callable(_resp_meta_setter):
                _resp_meta_setter(_resp_meta_provider)
            else:
                _logger.warning(
                    "响应元数据提供者已配置但处理器无 set_response_metadata_provider 入口（%s）——响应元数据不导出",
                    type(handler).__name__,
                )
    except BaseException:
        if _trajectory is not None:
            _trajectory.shutdown()
        raise


def create_a2a_app(
    handler: AgentHandler,
    *,
    name: str,
    description: str = "",
    #: Card 声明的版本。留空即取配置段的同名项（其默认值为 `1.0.0`）。
    version: str = "",
    #: 卡片对外声明的可调用地址（公开地址）。留空即「未配置」。
    #:
    #: 留空不缺省成 localhost，而是按请求地址推导。权威
    #: `CL-72445263acf0`：「若配置了公开 base URL，card 中相对 URL 必须按该公开 base 解析；
    #: **否则按当前请求地址解析**」；同文的 `CL-a1c72d0ab599` 重申一次。
    #: 上游同形：`AgentCardController.java` 的 `buildCard` 每次请求现构卡片，
    #: 配了公开地址用它、否则取 `request.getScheme()/getServerName()/getServerPort()`。
    #: 缺省成固定地址时，按卡片回连的对端会连到错误地址，那正是这条 MUST 要保护的一方。
    #: 沿革见台账 NAR-0534。
    url: str = "",
    #: Card 声明的技能项，每项 `{id, name, description, tags?}`。
    #:
    #: 权威列为 MUST（`CL-bea9bec4978c`）：
    #: 「如果 Agent 希望被其他 Agent 发现并作为工具调用，Agent Card 必须能声明 skills；
    #: 无 skills 的 Agent Card 不应被远程工具安装链误认为可调用工具集合」。
    #:
    #: 不传即取配置段 `runtime.a2a_access.skills`；传了以本参数为准。
    #: 上游同样由配置属性驱动：`AgentCardController.java` 的 `buildCard` 把
    #: `A2AProperties.skills` 逐项映射成 `AgentSkill`。
    #:
    #: 传空列表与不传不是一回事：空列表是「我声明这个 Agent 没有技能」，
    #: 会盖掉配置里的技能项；不传才是「本参数没有意见，用配置的」。沿革见台账 NAR-0535。
    skills: Optional[list] = None,
    #: northbound 暴露配置（`runtime.a2a_access.*`）。权威 `CL-38633e0f13a1`（MUST）
    #: 「Agent Card 必须支持由**运行时配置**与服务身份信息生成」与 `:80`
    #: 「A2A access 配置必须承载公开 base URL、Agent Card 元数据、skills、capabilities…」。
    #:
    #: 整份运行时配置（宿主用 `ConfigLoader` 加载后传进来）。不传就是不读配置：
    #: 本 SDK 嵌在宿主进程里，去哪找配置文件、读不读由宿主决定，SDK 不自行翻文件系统。
    #:
    #: 各段的分发：`a2a_access` → 卡片与能力位，`lifecycle` → 生命周期编排。
    #: 显式关键字参数一律优先，未给才取配置：宿主编程式写下的值不该被配置文件悄悄改掉，
    #: 而不写的项应当能从配置来，这正是「配置化生成」这条 MUST 的意思。
    #: 沿革见台账 NAR-0536。
    config: Optional[Any] = None,
    #: 护栏审计的落地实现（DFX-003 §4.9.6）。优先于扩展点配置
    #: `extensions.guardrail_audit_sink.impl`，最后缺省；宿主提供同类实现时整体覆盖缺省。
    #: 只在护栏启用时有意义——未启用时本参数被忽略。
    guardrail_audit_sink: Optional[Any] = None,
    access: Optional[A2AAccessConfig] = None,
    task_store: Optional[Any] = None,
    #: 就绪视图。宿主自建探测端点时要读它（宿主义务 H-LIFE-1B：
    #: 视图由 runtime 提供、端点由宿主自建）。不注入时本函数建一个，
    #: **并把同一个实例既交给生命周期又导出到 `app.state`**——
    #: 各建一个的话宿主读到的永远是初始值，而真实状态在另一个对象上变化。
    readiness: Optional[Any] = None,
    #: Task 状态观察者。FEAT-017 的状态投影据它生效（Task 进等待输入或终态时发投影）。
    #: 卡片级默认输入／输出模态（`CL-2311ca1cd63c` 第七项）。不传则读配置
    #: （`A2AAccessConfig.default_input_modes` / `default_output_modes`），
    #: 两处都空即不输出该字段。
    #:
    #: 配置必须接在本工厂这条生产路径上：只接到别的构造路径上时，服务出去的卡片
    #: 仍然表达不出该字段。沿革见台账 NAR-0537。
    card_default_input_modes: Optional[Sequence[str]] = None,
    card_default_output_modes: Optional[Sequence[str]] = None,
    task_observer: Optional[Any] = None,
    #: 按任务标识回答「这个 Task 属于哪个租户」，未知返回空串。
    #: FEAT-017 的跨租户读核验据它生效；不给则读这一侧完全透明。
    #: **必须与 `task_observer` 一起经本入参传**——宿主拿到 `app.state.task_store`
    #: 之后自己包装是无效的：协议库的处理器在那之前就已持有存储实例。
    task_tenant_of: Optional[Any] = None,
    #: 请求处理器的包装件工厂：拿到本工厂建的处理器、返回包装后的那个。
    #: **必须经本入参给**——路由在本工厂内部就已绑定处理器，宿主拿到
    #: `app.state.request_handler` 再包一层挂回去对外不生效。
    #: FEAT-017 的流引用闸门经它落地。
    request_handler_wrapper: Optional[Any] = None,
    push_config_store: Optional[Any] = None,
    session_store: Optional[Any] = None,
    push_sender: Optional[Any] = None,
    push_callback_cache: Optional[Any] = None,
    push_callback_authorizer: Optional[Any] = None,
    # 回调接收侧的受信来源清单。**与投递侧共用同一份**——同一批对端既是我方推送的
    # 目标、也是回调的来源。不注入即不做来源校验（鉴权仍然生效）。
    batch_runner: Optional[Any] = None,
    #: 批二：全链路与审计装配件（DFX-001）。**显式注入优先**；不传则按
    #: `openjiuwen.service.trajectory.link.*` 配置段装配（需要 `redis`）。
    trajectory_link: Optional[Any] = None,
    #: 批二执行树/审计存储的 Redis 客户端（`RuntimeRedisClient`）。
    #: 仅当未显式注入 trajectory_link 时用于按配置段装配。
    redis: Optional[Any] = None,
    #: 批二：是否暴露审计查询端点 `/manage/trajectory/**`（默认不挂——
    #: 管理面是否开放由部署方决定，鉴权归宿主运维面）。
    expose_trajectory_manage: bool = False,
    #: 管理端点的租户证实钩子（`(request) -> str`，宿主按认证身份实现）。
    #: 注入后端点门禁以证实值为准（未证实 403、声明与证实不符 403）；
    #: 不注入则保持声明-比对的第二道防线口径（见 manage_routes 模块说明）。
    trajectory_manage_tenant_of: Optional[Any] = None,
    # 两个等待窗口（Feat-Func-001b §6.2）。默认值见 wait_windows 模块——
    # 消费窗口须严格大于执行窗口，包装件在构造时校验该约束。
    execution_wait_s: float = DEFAULT_EXECUTION_WAIT_S,
    consume_wait_s: float = DEFAULT_CONSUME_WAIT_S,
    mount_path: str = "/a2a",
    #: `/a2a` 入口请求体整体大小上限（Func-036 §2.2 步骤 1 的 Content-Length 预检，超限或缺失回 413）。
    #: **`None` 即取配置段 `openjiuwen.service.a2a.max_message_bytes`**（默认 100MB）；传了以本参数为准，
    #: 与相邻 `access`／`init_fail_fast` 同一「显式优先」约定。取负值关闭预检（权威 §6.1 的 `-1`）。
    max_message_bytes: Optional[int] = None,
    init_hooks: Optional[Any] = None,
    #: 宿主的关停钩子（LIFO 执行，在轨迹 provider 与批二刷写之后）。
    shutdown_hooks: Optional[Any] = None,
    # 初始化钩子失败时的处置（`runtime.lifecycle.init_fail_fast`，Feat-Func-000b §4.2.2）。
    # **须透传到生命周期编排器**——只在编排器上支持而工厂不传，配置就到不了消费方。
    #: **`None` 哨兵，不是等值哨兵**：用「取值等于默认值」当哨兵分不出
    #: 「没传」与「显式传了默认值」——宿主显式写 `True`（恰为默认）时
    #: 会被配置里的 `false` 盖掉，与本文件两处「显式关键字参数一律优先」的承诺相反。
    #: 相邻的 `access`／`skills`／`card_default_*` 用的都是这个形态。
    init_fail_fast: Optional[bool] = None,
    # 关停排水的宽限期（`runtime.lifecycle.shutdown_timeout_s`，Feat-Func-000b §6.2），
    # 经本参数透传给生命周期编排；宿主义务 H-LIFE-3 依赖它可配。沿革见台账 NAR-0538。
    shutdown_timeout_s: Optional[float] = None,
    #: 任务级准入闸（Feat-DFX-002b 准入控制）。未注入即不设上限。
    #:
    #: 落点在 ASGI 中间件，不在 executor 内部：`AgentExecutor.execute()`
    #: 抛出的异常最终都要落进 a2a-sdk 自己的错误分类表（`A2A_REST_ERROR_MAPPING`）
    #: 才能变成 HTTP 状态码，而该表当前版本没有 503 这一项（只有
    #: 400/404/409/415/500/502 六种）。中间件在请求进入 sdk 路由之前直接判定、
    #: 直接构造 503 响应，不经过这张表。
    #:
    #: 上游 Java 的 HTTP 入口没有由并发上限驱动的 503（ext-java 的 503 只用于
    #: `task_store_unavailable` 与 `agent_not_ready`），并发闸在总线消费侧
    #: （`BusConcurrencyGuard`）。本实现在 HTTP 入口做准入是走在上游前面，不是与上游对齐。
    #:
    #: 与自定义 REST 入口应共用同一个实例，理由同该入口的同名参数文档。沿革见台账 NAR-0539。
    admission: Optional[TaskAdmissionGate] = None,
    #: 活跃任务查询（Feat-DFX-002b 活跃任务查询）。未注入即 `GET /v1/current_active_tasks`
    #: 按权威契约"ext 模块未加载"分支应答（200、空列表）。与自定义 REST 入口
    #: **应共用同一个实例**，理由同 `admission`。
    #:
    #: **登记与 `admission` 是否配置完全解耦**：只要本参数非空就登记，与
    #: `admission` 是否存在无关——`admission` 未配置或配置为"不限制"时，
    #: 登记用的 correlation_id 改为现场生成的 `uuid4`，权威契约"`max-concurrent-
    #: tasks=-1` 时 `currentActiveTasks` 仍返回实际数"才有登记动作可依附。
    #: 见 `_admission_middleware_dispatch` 与本函数下方挂载中间件那处的判断。
    active_task_query: Optional[ActiveTaskTracker] = None,
    #: 响应元数据提供者（Feat-Func-001b §6.3）。优先级：显式参数，其次扩展点按配置
    #: 选取（配置项 `openjiuwen.service.extensions.response_metadata_provider.impl`，与升级手册同；`resolve_extension` 首个
    #: 生产调用点），最后无。选定后经 `getattr(handler, "set_response_metadata_provider", None)`
    #: 探测注入，注入前用 `require` 校验；处理器没有该入口时记警告、不抛。
    response_metadata_provider: Optional[ResponseMetadataProvider] = None,
) -> FastAPI:
    """装配标准 A2A 入口：handler → orchestrator → executor → a2a-sdk 路由 → 挂载 /a2a。

    handler 由调用方注入（真实接 agent-core Runner 的 Handler，测试注入 stub）。
    task_store 未注入时用 a2a-sdk InMemoryTaskStore（默认，无外部依赖）。
    push_config_store/push_sender 注入、且配置开关 `openjiuwen.service.a2a.push-notifications`
    打开时启用 runtime-to-runtime webhook 终态回调（FEAT-001 §4.5；未注入或开关未开=不声明该能力、
    回调接收入口回未实现）；SDK RequestHandler 承接终态分发。

    **生命周期钩子的挂载**：本工厂产出的 app 会挂上 `runtime_lifespan`，由它承担处理器
    启停与关停排水。**挂载点必须在这里**：钩子只被导出、无人挂载，等于「有定义、无挂载」，
    与 `3fa3094` 的「有定义、无调用」是同一个病，只是层级不同（独立验收 A-1 实证过这一环曾是断的）。
    宿主若用自己的 FastAPI 应用，则直接使用导出的 `runtime_lifespan`。

    **Card 能力位取投递与回灌之与**：注入 push_config_store **且** 注入了能认领回调的
    批次执行件，才声明 pushNotifications=true。对齐上游的能力开关判定——它同样把
    「回灌处理器不是空操作实现」列为条件之一。只看投递侧会让客户端配了回调地址
    却永远等不到结果。
    §5.2 定的是"未激活 webhook 不得声明 true"；其对偶同样是硬约束——**激活了却不声明，
    SDK 会以 PushNotificationNotSupportedError 拒绝全部 Create/Get/List/Delete**，能力在线上
    等于不存在。故此处由注入事实推导能力位，不留"装了但没开"的裂缝。
    """
    # ── 装配期契约校验 ──
    # 宿主是外部代码，可以传任何东西进来。不校验时故障推迟到请求打进来才出现，
    # 而那时对外只有一个通用内部错误码，集成方看不出是自己少了方法；方法名拼错时
    # 甚至启动钩子从未被调用而请求照样成功。沿革见台账 NAR-0540。
    require_present(handler, AgentHandler, param="handler")
    # 任务存储是**协议库的类型**，不在我方端口面内——按协议库基类校验，不自造一份协议。
    # 自造会让「满足我方协议但不满足协议库基类」的对象通过装配，而真正消费它的是协议库。
    if task_store is not None and not isinstance(task_store, TaskStore):
        raise ContractViolation(
            f"参数 `task_store` 的注入物 {type(task_store).__name__} 不是协议库的任务存储"
            f"（{TaskStore.__name__}）。消费它的是协议库自身，故按其基类校验。"
        )
    require(session_store, SessionRequestStore, param="session_store")
    require(push_callback_cache, RuntimeRedisClient, param="push_callback_cache")
    # 批次执行件同时承两个契约：批次执行与回调回灌。**两个都校验**——
    # 回灌那半决定推送能力位（见下），批次执行那半决定委派能不能发出去。
    require(batch_runner, RemoteBatchRunner, param="batch_runner")
    # 鉴权件有协议却一直没校验。它是回调入口的第一道门——注入一个方法名拼错的对象时，
    # 属性探测落空即当「未配鉴权」处理，而部署方以为自己配了。
    require(push_callback_authorizer, CallbackAuthorizer, param="push_callback_authorizer")

    # ── northbound 暴露配置的取值（权威 `CL-44f03f7a1b77`、`:74`）──
    #
    # **显式关键字参数优先，未给才取配置**。宿主编程式写下的值不该被配置文件悄悄改掉；
    # 而没写的项要能从配置来——那正是「Card 由运行时配置生成」这条 MUST 的内容。
    _access = access if access is not None else _section(config, "a2a_access", A2AAccessConfig)
    _lifecycle = _section(config, "lifecycle", None)
    _init_fail_fast = (
        init_fail_fast if init_fail_fast is not None
        else getattr(_lifecycle, "init_fail_fast", DEFAULT_INIT_FAIL_FAST)
    )
    _shutdown_timeout_s = (
        shutdown_timeout_s if shutdown_timeout_s is not None
        else getattr(_lifecycle, "shutdown_timeout_s", DEFAULT_DRAIN_GRACE_S)
    )
    _max_message_bytes = (
        max_message_bytes if max_message_bytes is not None
        else _section(config, "a2a", A2AConfig).max_message_bytes
    )
    # 轨迹能力装配（DFX-001 批一）。**默认关闭**：配置 `openjiuwen.service.otel.enabled=true`
    # 才装配，未启用时零行为零开销（version-scope 的默认关闭 MUST）。
    #
    # 装配成功时三件事：① 注入 handler（按请求绑会话过滤委托 rail）；
    # ② 关停钩子挂 provider 的 forceFlush→shutdown（lifespan 的 shutdown_hooks）；
    # ③ 收尾时给 app 套 TraceRootMiddleware（http.request SERVER 根 span，见本函数尾部）。
    from agent_runtime.bootstrap.trajectory import maybe_assemble_link  # noqa: PLC0415

    _trajectory = _attach_trajectory(handler, config)

    _install_response_metadata_provider(handler, config, response_metadata_provider, _trajectory)
    # **执行环境送达开关**（Feat-DFX-002b §6.2）：配置段在这里才真正作用到处理器。
    # 紧接 `set_trajectory` 注入点之后、批二装配之前——它与轨迹无关，放在注入点这一群
    # 里只是因为它同样是「读一段配置、按名字探测一个注入口」。开关缺省关闭，此时本调用
    # 连注入口都不碰，处理器保持自己的缺省（判据 V14 的「配置缺省」组）。
    from agent_runtime.bootstrap.agentcore_wiring import inject_request_context  # noqa: PLC0415

    inject_request_context(handler, config)

    # 批二装配（DFX-001 全链路与审计）。**与批一可独立启停**。
    #
    # **装配顺序约束（关键，违反则委托边静默采不到）**：影子 Task 的 save 由
    # 批次执行器经其自有存储完成（`batch_runner.py:611,685,769`），而该存储由宿主
    # 在调本工厂**之前**经 `build_remote_batch_runner(task_store=...)` 注入——
    # 故装饰必须在宿主 wiring 的最前一步完成。本工厂对传入的 task_store 先装饰、
    # 且把**早建的批次执行器的存储经其公开 `replace_task_store` 换为同一装饰实例**——否则装饰只包住
    # 本工厂这份，批次执行器的影子 save 全部绕行，批次的「parent→member」边
    # 一条也采不到，且无任何报错信号（静默断链形态）。
    _link = trajectory_link if trajectory_link is not None else maybe_assemble_link(
        config, redis=redis, session_store=session_store
    )
    # 批二审计的工具决策上报面注入批一 rail 工厂（X3）——两批可独立启停，
    # 任一侧缺席即零行为；注入点在两批都就位之后。
    if _trajectory is not None and _link is not None:
        _trajectory.tool_observer = _link.audit.record_tool_call
        # cascade.turn_index（version-scope 注3）：chain span 启动时写轮次序号，
        # 数据源是执行树开轮点写入的载体值。仅两批同开才注册——批二关闭时
        # 该 processor 不在管线里、属性缺省（与批一独立启停）。
        from agent_runtime.adapters.outbound.trajectory.processors import (  # noqa: PLC0415
            TurnIndexSpanProcessor,
        )

        _trajectory.provider.add_span_processor(TurnIndexSpanProcessor())
    _description = description or _access.description
    _version = version or _access.version
    _streaming = _access.capabilities.streaming
    _configured_skills = [_skill_fields(spec) for spec in _access.skills]
    _skills = skills if skills is not None else _configured_skills
    # 三态取值，不能把「没配」压成「配成空」：
    # 入参给了就用入参（含显式空列表 = 宿主要关掉）；
    # 入参没给而配置非空就用配置；两处都没给则传 `None`，
    # 由 `build_agent_card` 用上游默认值填。两处都空时若传 `[]`，构造函数看到的是
    # 「显式关掉」，卡片上缺这两个字段，与上游默认表现相反。沿革见台账 NAR-0541。
    _in_modes = (
        card_default_input_modes
        if card_default_input_modes is not None
        else (list(_access.default_input_modes) or None)
    )
    _out_modes = (
        card_default_output_modes
        if card_default_output_modes is not None
        else (list(_access.default_output_modes) or None)
    )
    # 卡片端点地址：显式 `url` 优先；否则由公开 base URL 与 JSON-RPC 路径组装；
    # 两者都没有即留空，交由 `_endpoint_url_for` 按请求地址推导（`CL-72445263acf0`、`:104`）。
    _endpoint_url = url or (
        f"{_access.public_url.rstrip('/')}{_access.json_rpc_path}/"
        if _access.public_url
        else ""
    )

    # 就绪视图先建：**与 `app.state` 导出的是同一个实例**——各建一个的话宿主读到的
    # 永远是初始值，而真实状态在另一个对象上变化。
    _readiness = readiness if readiness is not None else RuntimeReadiness()

    # ── 工具安全护栏的装配（DFX-003 §4.4、§6.3）──
    #
    # **接在组装实例之前**：编排器（在 `assemble_instance` 里构造）要收受理件
    # （`confirmation_handoff`，经 `InstanceComponents` 交入）；顺序倒过来就得在编排器上
    # 补一个 setter，那是第二套注入面。
    #
    # `task_store_present=True` 是**这一入口的真实事实**：A2A 入口未注入存储时用协议库
    # 的内存存储，取消终态总有地方落；REST 入口另有一套判定（§4.2.5）。
    #
    # 护栏未启用时这三步都是空操作：wiring 只给「仅剥除」受理件，attach 与 require 直接返回。
    guardrail_wiring = build_guardrail_wiring(
        config,
        audit_sink=guardrail_audit_sink,
        task_store_present=True,
    )
    attach_guardrail(handler, guardrail_wiring)
    # ── 单实例装配（Feat-Func-037b §4.3）：编排器、执行器、任务存储（含对外视图
    # 与批二装饰）、协议库请求处理器、续跑件、等待窗口包装、回调接收器全部在
    # `assemble_instance` 内原样完成；旧入口在这里只调一次。可观察面（路由表、
    # 三种来源的 Card、`app.state` 键集、`lifespan_context` 读取形状、签名）被
    # `tests/test_single_instance_baseline.py` 对抽取前录下的基线逐字钉死，
    # 任何一步漂移基线转红。每实例私有件在 `InstanceComponents`，进程级共享件
    # 在 `ProcessShared`。──
    components = InstanceComponents(
        task_store=task_store,
        batch_runner=batch_runner,
        trajectory_view=_trajectory,
        push_config_store=push_config_store,
        push_sender=push_sender,
        push_callback_cache=push_callback_cache,
        session_store=session_store,
        active_task_query=active_task_query,
        task_observer=task_observer,
        task_tenant_of=task_tenant_of,
        request_handler_wrapper=request_handler_wrapper,
        trajectory_link=_link,
        confirmation_handoff=guardrail_wiring.confirmation_handoff,
    )
    shared = ProcessShared(
        config=config,
        readiness=_readiness,
        admission=admission,
        trajectory=_trajectory,
        execution_wait_s=execution_wait_s,
        consume_wait_s=consume_wait_s,
        max_message_bytes=_max_message_bytes,
        push_callback_authorizer=push_callback_authorizer,
    )
    # 卡片能力位与回调接收入口读同一个判定（`instance_assembly.push_capability_enabled`）：
    # 两处各算一遍会出现卡片声明可用而端点回未实现，权威 `CL-38633e0f13a1` 逐字禁止。
    # 按契约判、不用 `isinstance`、五项之与加配置开关的完整理由见该函数文档。
    # 沿革见台账 NAR-0542。
    push_capability_enabled = _push_gate(components, shared)

    def _card_with_endpoint(endpoint_url: str):
        """按给定的可调用地址构一张卡片，三处发现端点共用本函数。

        权威 `CL-2311ca1cd63c` 要求兼容端点返回与标准端点等价的表面；卡片按请求现构，
        等价性由共用这一个构造函数承担。沿革见台账 NAR-0543。
        """
        return build_agent_card(
            name=name,
            description=_description,
            version=_version,
            url=endpoint_url,
            streaming=_streaming,
            # 读集中判定，**与回调接收入口同源**（理由见 `push_capability_enabled` 的说明）。
            push_notifications=push_capability_enabled,
            skills=_skills,
            default_input_modes=None if _in_modes is None else list(_in_modes),
            default_output_modes=None if _out_modes is None else list(_out_modes),
        )

    def _endpoint_url_for(request: Any) -> str:
        """卡片声明的可调用地址：配了公开地址用它，否则按**本次请求的地址**推导。

        权威 `CL-72445263acf0` 与 `:104` 的 MUST。形态照上游
        `AgentCardController.java`——它取 servlet 的
        `getScheme()` / `getServerName()` / `getServerPort()` 三段拼base，
        **端口总是显式写出**，故此处对默认端口也补齐，不省略。

        **挂载前缀为空时推不出端点路径**：那时本应用被宿主当子应用挂到别处，
        JSON-RPC 落在哪个前缀下由宿主决定，本模块无从知晓（同 H-SERVE-8 的分工）。
        此时只给站点基址，由宿主按其挂载点配 `url` 或自行注册卡片路由。

        **反向代理后须由宿主开启转发头处理**：本函数读的是本进程看到的请求地址。
        上游依赖 servlet 容器的同一机制，二者的前提一致。
        """
        if _endpoint_url:
            return _endpoint_url
        port = request.url.port or (443 if request.url.scheme == "https" else 80)
        suffix = f"{mount_path}/" if mount_path else "/"
        return f"{request.url.scheme}://{request.url.hostname}:{port}{suffix}"

    async def _serve_card(request: Any) -> JSONResponse:
        """卡片发现端点：**每次请求现构**，序列化沿用协议库的同一函数。

        协议库自带的卡片路由把卡片对象闭包捕获、装配期一次成型，
        其 `card_modifier` 钩子拿不到请求对象——按请求地址推导在它上面做不到，
        故自建路由。序列化仍用协议库的 `agent_card_to_dict`，对外表面逐字不变。
        """
        return JSONResponse(agent_card_to_dict(_card_with_endpoint(_endpoint_url_for(request))))

    def _card_routes(card_url: str) -> list:
        return [Route(card_url, _serve_card, methods=["GET"])]

    #: 供协议库请求处理器与宿主取用的静态卡片。**它带的是配置值**（未配则为空串）——
    #: 请求地址推导只能在请求期做，静态卡片没有请求可依。宿主若要在站点根另注册
    #: 发现端点（宿主义务 H-SERVE-8），应当用下面导出的构造函数而不是这张。
    card = _card_with_endpoint(_endpoint_url)

    spec = InstanceSpec(agent_id=name, handler=handler, card=card)
    instance = assemble_instance(spec, components, shared)
    # **装配途中漏传受理件的兜底**（DFX-003 §4.4）：配置启用护栏而编排器没有带受理实现的
    # 受理件（缺属性或为假）→ 启动失败，不静默无护栏。
    require_guardrail_orchestrator(config, instance.orchestrator)
    # **建路由走带守卫的那个入口，不直接用协议库的 `create_jsonrpc_routes`**：
    # 它在协议库的路由外面套一层 Part 校验（FEAT-036 的协议层校验，`FEAT-036:30`）。
    # 守卫是路由构造的一部分、不是可关闭的中间件——请求要到业务 Agent，必然已经过它。
    # **下方无尾斜杠那条也必须用同一个入口**，理由见那一处。
    # 调用上下文构造件携带准入租约（Feat-DFX-002b：额度归还点在任务执行结束）：
    # 中间件挂载条件与这里同一条——两条入口都没配时不传，行为与配置前逐字
    # 相同。两处路由构造点**共用同一个构造件实例**，漏传一处即退回应答级
    # 释放（详设 §4.5 第 2 点，判据 RL16、变异 MA32）。
    _lease_builder = (
        LeaseCarryingContextBuilder()
        if admission is not None or active_task_query is not None
        else None
    )
    a2a_routes = _card_routes(WELL_KNOWN_CARD_PATH) + guarded_jsonrpc_routes(
        instance.guarded_dispatch, rpc_url="/", context_builder=_lease_builder  # type: ignore[arg-type]
    )
    # 完成回调接收入口（Feat-Func-001b §3.1）。协议库的路由目录没有这一条，必须自建。
    # 接收器在 `assemble_instance` 里按能力门五项之与构建（判重存储、回灌能力、
    # 判重存储非空、鉴权件都在其中）；本函数只负责把它包成路由——**路由总是注册，
    # 能力未开启时回 501 加 JSON 体**（404 与 501 对投递方的含义不同，见
    # `_build_push_callback_route` 的说明）。
    a2a_routes = a2a_routes + [_build_push_callback_route(instance.callback_receiver)]

    async def _link_start() -> None:
        """批二启动钩：启动后台刷写任务（在事件循环内执行，由 init_hooks 调用）。"""
        if _link is not None:
            _link.start()

    app = FastAPI(
        lifespan=partial(
            runtime_lifespan,
            # 不绑关停幂等载体：关停只有一个触发点（生命周期退出时的 `finally`），
            # 全仓再无第二处调用那五步。跨调用存活的标志会让第二个生命周期启动了处理器
            # 却不再停它，造成资源泄漏。判据：
            # `test_the_assembled_app_starts_and_stops_handlers_once_per_cycle`。
            # 沿革见台账 NAR-0544。
            readiness=_readiness,                 # **与 app.state 导出的是同一个实例**：
                                                  # 各建一个的话宿主读到的永远是初始值，
                                                  # 而真实状态在另一个对象上变化。
            handlers=(handler,),                  # 启动阶段调 start()，关停阶段 LIFO 调 stop()
            # 宿主的启动逻辑 + 批二的 link 启动钩子；挂了 lifespan 后 on_event 失效
            init_hooks=(
                *((init_hooks or ())),
                *((instance.continuation.start,) if instance.continuation is not None else ()),
                *((_link_start,) if _link is not None else ()),
            ),
            init_fail_fast=_init_fail_fast,
            # **传合并值，不是原始入参**：同处的 `init_fail_fast` 传的是合并值，
            # 只有这一项传的是没合并过的参数，于是配置里的宽限期到不了消费方，
            # 而判据断的是 `app.state` 那份镜像——镜像与消费方分叉时读不出来。
            drain_grace_s=_shutdown_timeout_s,
            streams=instance.streams,  # 关停排水看的是编排层真正登记在途流的那张表
            # 轨迹 provider 的停机收尾（forceFlush→shutdown）经 lifespan 的 `shutdown_hooks`
            # 透传。沿革见台账 NAR-0545。
            shutdown_hooks=(
                # **按「被依赖的先注册」排**：关停钩子按注册逆序执行（`lifespan._run_shutdown_hooks`，照上游
                # `ShutdownPhaseExecutor` 的 `Collections.reverse`）。宿主的钩子关 TaskStore 与缓存，是被依赖方，
                # 注册在最前、最后执行；内部收尾倒序注册，执行顺序为续跑收尾 → 轨迹 provider → 批二刷空 →
                # 宿主钩子，与改逆序之前一致。倒过来排时缓存先关，批二随后刷空的审计写入落不进去。
                *((shutdown_hooks or ())),  # 宿主的关停钩子随本装配一并透传（L10）
                *((_link.stop,) if _link is not None else ()),
                *((_trajectory.shutdown,) if _trajectory is not None else ()),
                # 先停回调续跑的等待/退避并收尾，再允许宿主关闭 TaskStore。
                *((instance.continuation.shutdown,) if instance.continuation is not None else ()),
            ),
        )
    )
    app.mount(mount_path, Starlette(routes=a2a_routes))
    # 活跃任务查询路由（Feat-DFX-002b 活跃任务查询）：不论 `admission`/`active_task_query`
    # 是否配置都要挂；未配置时它按权威契约「ext 模块未加载」分支应答（200、空列表），
    # 这是字面要求。
    #
    # 用 `app.routes.extend`，不用 `app.include_router`：`APIRouter.include_router`
    # 会用 `_merge_lifespan_context` 无条件重写 `app.router.lifespan_context`——
    # 即便被并入的子路由自己没有声明 lifespan，合并后的结果也从
    # `functools.partial`（生命周期编排真正绑定的那份参数）退化成一个不透明的
    # 包装函数，`.keywords` 读不出来了，而判据依赖从 `app.router.lifespan_context.keywords`
    # 读出生命周期绑定参数。本文件其余路由注册点同样用 `app.routes.extend`。
    # 沿革见台账 NAR-0546。
    app.routes.extend(build_active_task_router(active_task_query).routes)
    # **挂载条件是"`admission` 或 `active_task_query` 至少有一个非空"，不再是
    # 单看 `admission`**（Feat-DFX-002b 活跃任务查询，登记与准入解耦之后的调整）：这个
    # 中间件同时承担两件事——准入判定（需要 `admission`）与活跃任务登记
    # （只需要 `active_task_query`）。未配置准入闸/配置为不限制、但注入了
    # `active_task_query` 的部署，仍需要这段中间件跑起来才能登记——否则
    # `_admission_middleware_dispatch` 内部即便把 `tracking_id` 算对了，也没有
    # 机会被调用到，`GET /v1/current_active_tasks` 在这种部署下仍会恒为空。
    if admission is not None or active_task_query is not None:
        # **必须在 `app.mount` 之后添加**：中间件按加入顺序包裹 ASGI 调用链，
        # 加在挂载之前或之后对这一条不敏感（中间件拦截的是进 `app` 的请求，
        # 与"何时把 A2A 子应用挂上去"是两件事），放在紧邻挂载点之后只是保持
        # 阅读顺序上"先挂载、再给这条挂载点配门禁"的直觉。
        app.add_middleware(
            BaseHTTPMiddleware,
            dispatch=_admission_middleware_dispatch(mount_path, admission, active_task_query),
        )
    # 请求体整体大小预检（Func-036 §2.2 步骤 1）：Content-Length 缺失或超上限回 413，先于 JSON 解析。
    #
    # **必须加在准入中间件之后**：`add_middleware` 把后加的包在外层，准入中间件要读整份报文
    # 取 `method`，预检排在它里面就晚于那次读取，「先于解析拒绝」落空。上游 Java 同一判定
    # 写在控制器最前、解析与准入之前，顺序一致。
    app.add_middleware(
        MessageSizePrecheck, mount_path=mount_path, max_message_bytes=_max_message_bytes
    )
    # 无尾斜杠路径直接承载（§2.3.1.3）。权威 `CL-9ccb49675251` 与 `:36` 均为 MUST：
    # 必须通过 `POST /a2a` 和 `POST /a2a/` 承载 JSON-RPC，上游为此在控制器上一次映射两条。
    #
    # 不能靠关闭尾斜杠重定向来实现：挂载点的路径正则要求前缀后必须有斜杠
    # （`^/a2a/(?P<path>.*)$`），无尾斜杠那条本就没有路由，重定向只是在替它兜底；
    # 关掉兜底后它直接变 404。
    #
    # 与挂载点不冲突、注册顺序无关：二者匹配的是互斥的路径集合。
    #
    # 复用同一个请求处理器：另建会产生两套任务存储与两套等待窗口，
    # 同一调用打两条路径会落到互不可见的两份状态上。
    #
    # 挂载前缀为空时不注册——那时本应用被宿主当子应用挂到别处，
    # 无尾斜杠路径是什么由宿主的挂载点决定，本模块无从知晓（同 H-SERVE-8 的分工）。
    # 沿革见台账 NAR-0547。
    if mount_path:
        # 用包装后、带守卫的那个入口，与带尾斜杠挂载子应用那条同源。两条路径承载同一个
        # 协议入口，任何对外收敛（回调配置管理方法不暴露、Part 校验）都必须同时落在两条上；
        # 只落一条时合规的那条一切正常，绕过的那条上回调配置管理方法可用、超限与非法 base64
        # 的报文直达业务 Agent，且无人察觉。`part_rules.guarded_jsonrpc_routes` 是两处共用的
        # 那一个入口，从结构上杜绝改一处漏一处。沿革见台账 NAR-0548。
        app.routes.extend(
            guarded_jsonrpc_routes(
                instance.guarded_dispatch, rpc_url=mount_path, context_builder=_lease_builder  # type: ignore[arg-type]
            )
        )
    # 站点根的两条卡片发现端点（§2.3.1.1）。权威 `CL-f88ad31930db` 为 MUST：runtime 必须提供
    # 标准路径、并兼容旧版路径，二者均按 RFC 8615 定义在**站点根**。
    #
    # **注册在根应用上，不能放进上面那个子应用**：子应用的路由会被挂载前缀叠加，
    # 落成 `/<前缀>/.well-known/...` 而根路径仍是 404。该失效是静默的——
    # 叠加出来的路径合法且返回 200，只有真去请求站点根才看得见。
    #
    # **三条共享同一张卡片对象**：各自构造会产生三张可能不一致的卡片，对外表现为
    # 同一个 Agent 在不同发现路径上声明了不同能力。`CL-2311ca1cd63c` 要求兼容端点返回
    # 与标准端点**等价**的表面，共享同一对象是满足它最直接的方式。
    for card_url in (WELL_KNOWN_CARD_PATH, WELL_KNOWN_CARD_ALIAS_PATH):
        app.routes.extend(_card_routes(card_url))
    # 导出卡片对象供宿主取用（宿主义务 H-SERVE-8）。把本应用当子应用挂到前缀下的宿主，
    # 须在其站点根另注册那两条路径，而**必须用这同一张卡片**——另建一张就回到了
    # 「同一个 Agent 在不同发现路径上声明不同能力」。不导出的话宿主只能自己再造一张。
    app.state.agent_card = instance.card
    # 导出编排器供宿主取用，使自定义 REST 入口能与本入口**共用同一个**执行链路。
    #
    # 权威 `CL-d97028854c2a`「自定义 REST 入口不得绕过标准 Agent 执行链路形成私有执行路径」、
    # `:208`「必须复用标准 Agent 执行、Task、错误、取消、中断和租户上下文，不得建立私有
    # 执行链路或私有状态 owner」。上游把这条落成**容器里只有一个编排器实例**：
    # `A2AAutoConfiguration.java` 的 `defaultRemoteAgentCaller` 以 `@ConditionalOnMissingBean(ServeOrchestrator.class)`
    # 产出唯一的 `A2AEnabledServeOrchestrator`（带远端调用件），协议入口的执行器与自定义
    # REST 控制器（`QueryMvcController.java` 的 `QueryMvcController` 注入 `ObjectProvider<ServeOrchestrator>`）
    # 取到的是同一个 bean。存量同样如此：`.legacy-oracle/applications/a2a_service/app.py` 自述
    #「两条路径共用同一个 Executor + RedisTaskStore，Task 状态一致」，`:570` 把它挂到
    # `app.state.executor`，自定义 REST 入口在 `api/dispatch.py` 的 `_dispatch_body` 从那里取。
    #
    # **不导出的后果不是不便，是两条入口执行结果不同**：宿主只能另建一个编排器，
    # 而批次执行件只装配在本工厂这一侧，于是同一 handler 同一输入在 REST 入口上
    # 任何远端委派都被翻成 `REMOTE_ORCHESTRATION_NOT_CONFIGURED` 错误块
    #（`application/serve.py` 的 `stream_query`），标准入口上却真的发出并回填。
    # 另一半代价是在途流登记表也成了两份，关停排水只覆盖本入口那一张。
    app.state.orchestrator = instance.orchestrator
    # 导出**未经对外视图包装的原始任务存储**，供自定义 REST 入口复用标准 Task
    #（权威 `CL-81951e981550`「必须复用标准 Agent 执行、**Task**……不得建立私有状态 owner」）。
    #
    # **导出的是原始存储而非对外视图**：视图按标识前缀拒绝影子任务，
    # 而 REST 侧读写的是自己会话的普通 Task，两者不冲突；但视图是给协议库的
    # 请求处理器用的，把它交出去会让 REST 侧的读写受一层与它无关的过滤。
    # 同一理由已写在 `bootstrap/remote_wiring.py` 的批次执行件装配上。
    # **日志的 agent 关联在这里一次性落**（`CL-d8f7165a3839`）：
    # 三个关联标识里 task 与 context 是每次调用才有的、逐处带，
    # 而 agent 是装配期确定、此后不变的进程级常量——
    # 逐处手写等于把一个常量抄二十八遍，漏一处就断一条排查链，
    # 而漏了不会有任何东西提醒。
    install_agent_identity(name)

    #: **交给宿主的是只读视图**，不是读写全集（详设 §2.3.1 的 V16）。
    #: 全集含 `mark_*`，落到宿主手里意味着降级读数可被抹平且不留痕迹——
    #: 那正是降级启动这条防线要防的事，等于锁装好了钥匙插在门上。
    app.state.readiness = ReadinessView(_readiness)

    app.state.task_store = instance.task_store
    # 导出**对外服务的那个处理器**（套了等待窗口与推送配置收敛两层，
    # 且经过宿主的包装件工厂），不是最内层那个原始的。
    #
    # **导出未包装的等于窗口失效，而失效是静默的**：宿主拿它去装总线消费时，
    # 两个等待窗口一次都不生效，长执行把连接一直挂住，看起来只是「慢」。
    # 同理，宿主的包装件（例如 FEAT-017 的流引用闸门）也不在那条链上。
    app.state.request_handler = instance.guarded_dispatch
    #: 生命周期的最终取值（配置段与显式传参合并之后）。
    #: **导出它是为了让「配置真的被用上」可判**——只验「参数被接受」的判据，
    #: 在装配根收下配置却不分发时照样绿。
    app.state.runtime_lifecycle_settings = {
        "init_fail_fast": _init_fail_fast,
        "shutdown_timeout_s": _shutdown_timeout_s,
    }

    #: **执行入口：未套等待窗口的那个处理器**（`CL-212432c8c82b`）。
    #:
    #: 与上面那个的区别必须一眼分清，否则下一个人还会传错：
    #: `request_handler` 是**对外服务**的那个（套了等待窗口与推送配置收敛两层），
    #: HTTP 调用方在等一个响应，那层包装决定它等多久；
    #: `execution_handler` 是**执行入口**，总线调用方不在等响应——它按事件收结果，
    #: 套上等待窗口就会让消费确认被拖到执行终态之后，
    #: 而权威逐字禁止「等待 Agent 执行终态后才确认消费」。
    #:
    #: **这不是绕过标准执行链路**（`CL-d97028854c2a`）：等待窗口不是执行链路，
    #: 它是 HTTP 响应时机的包装件。执行器、Task 存储、编排器完全共用同一套。
    app.state.execution_handler = instance.request_handler
    # 批二但未开批一：管理端点与执行树仍要可挂（link 独立启停）。
    if _link is not None and expose_trajectory_manage:
        from agent_runtime.adapters.inbound.trajectory.manage_routes import (  # noqa: PLC0415
            build_trajectory_manage_routes,
        )

        app.routes.extend(build_trajectory_manage_routes(
            _link.store, tenant_of=trajectory_manage_tenant_of
        ))
    if _trajectory is not None or _link is not None:
        # http.request SERVER 根 span（DFX-001 批一）——纯 ASGI 中间件套在最外层，
        # 对 mount 进来的子应用与根路由统一生效。app 是纯 ASGI 可调用，包装即生效。
        #
        # **批二单开（批一关闭）也要套**（X4）：中间件同时是标识归一的唯一归一点
        # （resolve_identity 四级 + 载体写入）——只开 link 时若没有它，执行树/审计
        # 全部拿不到归一后的 trace_id，上游传入的 traceparent 也被丢弃。
        # 此时 tracer 用 NoOp：span 全部 non-recording（零导出开销），
        # 归一与载体写入照常。
        #
        # **拦截前缀跟随 mount_path**：默认 ("/a2a", "/v1")；宿主改挂载前缀时
        # 用默认值会让轨迹在该部署下静默失效。
        from opentelemetry import trace as _ot_trace  # noqa: PLC0415

        from agent_runtime.adapters.inbound.trajectory.middleware import (  # noqa: PLC0415
            TraceRootMiddleware,
        )

        if _trajectory is not None:
            app.state.trajectory = _trajectory
        # mount_path 归一：带尾斜杠时无斜杠路由（POST /a2a）会被漏拦；
        # 空挂载（宿主把本应用挂到别处）时无法知道实际前缀，只拦 /v1 并打出可见日志。
        # `"/".rstrip("/")` 得空串——startswith("") 恒真会把运维面也拦进来，
        # 故归一后再判一次空（与空挂载同处理）。
        _mount_prefix = (mount_path or "").rstrip("/")
        _intercept = (_mount_prefix, "/v1")
        if not _mount_prefix:
            _intercept = ("/a2a", "/v1")
            _logger.warning(
                "mount_path 为空或为根（宿主外挂子应用）：轨迹拦截前缀回退 %s——"
                "实际挂载点若不是 /a2a，http.request 根 span 将不产生", _intercept,
            )
        _logger.info("轨迹拦截前缀：%s", _intercept)
        return TraceRootMiddleware(
            app,
            tracer=_trajectory.tracer if _trajectory is not None else _ot_trace.NoOpTracer(),
            filter_path=lambda p: p.startswith(_intercept),
            agent_name=name,
            identity_lookup=_link.identity_lookup if _link is not None else None,
        )
    return app


#: 回调能力未开启时的对外文案。逐字对齐上游控制器的同一分支。
CALLBACK_NOT_ENABLED_MESSAGE = "push notification callback is not enabled"


def _build_push_callback_route(receiver: Optional[PushCallbackReceiver]):
    """把接收器包成一条路由；接收器为空表示能力未开启。

    **路由总是注册**：能力未开启时回 501 加 JSON 体，而不是不建路由让框架回 404。
    对投递方而言两者含义不同——404 是「地址不存在」，它会怀疑自己配错；
    501 是「地址对、这个部署没开这个能力」，它知道该去找部署方。

    **错误表面由本函数产出，不经协议库**——这条路由是自建的，协议库不为它映射错误
    （Feat-Func-001b §3.2 的红线：错误映射不得越界）。
    """
    # `JSONResponse` 与 `Route` 顶部已导入，此处只取 `Request`——
    # 重复导入会遮蔽外层同名，静态检查按「覆盖外部作用域标识符」判违规。
    from starlette.requests import Request

    async def _endpoint(request: Request) -> JSONResponse:
        if receiver is None:
            # 501 + JSON，逐字对齐上游：其控制器在能力开关不成立时走同一形态。
            return JSONResponse(
                {"error": CALLBACK_NOT_ENABLED_MESSAGE}, status_code=501
            )
        try:
            body = await request.json()
        except Exception:  # noqa: BLE001  请求体非法 JSON 是协议层错误，不进接收器
            return JSONResponse({"error": "请求体不是合法 JSON"}, status_code=400)
        try:
            result = await receiver.receive(dict(request.headers), body)
        except CallbackRejected as rejected:
            return JSONResponse({"error": rejected.reason}, status_code=rejected.status)
        return JSONResponse(result, status_code=200)

    return Route(
        "/push-notifications/callback", endpoint=_endpoint, methods=["POST"]
    )


def _section(config: Any, name: str, fallback: Any) -> Any:
    """从整份配置里取一段；没有配置或没有那一段就退回默认。

    **按属性取而不是按字典取**：配置模型是数据类，段名即字段名；
    宿主若传进来一个形状不符的对象，这里拿不到那一段而不是抛出——
    配置缺失不该让服务起不来（权威要求「配置中未声明的字段必须有可解释的默认值」）。
    """
    section = getattr(config, name, None)
    if section is not None:
        return section
    return fallback() if callable(fallback) else fallback
