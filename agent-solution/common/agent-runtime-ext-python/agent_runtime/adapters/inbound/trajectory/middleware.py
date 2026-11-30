# coding: utf-8

"""TraceRootMiddleware：`http.request` SERVER 根 span（纯 ASGI 中间件）。

version-scope DFX-001：每次执行投射为一棵轨迹树，根节点是 SERVER 类型的入口
span（`http.request`），每条 trace 恰一个；根 span 携带请求摘要与响应摘要
（合法 JSON）、`session.id`、`openjiuwen.trace.id`。

## 为什么是纯 ASGI

不依赖 FastAPI/Starlette API，两个入口工厂（a2a/rest）产出的任何 ASGI app
都能挂；批二的标识归一也落在这里（唯一归一点，通道内不再各自解析）。

## 三个实现期必踩的点（都写在这里）

1. **读请求体必须缓存并重放**：直接消费 `receive` 通道，下游端点将永远等
   不到请求体。本中间件读全量后构造新的 receive 逐条回放。
2. **SSE 响应侧包装 send 通道收尾**：流式响应的 span 时长必须覆盖完整流
   （version-scope「流式场景根节点时长必须覆盖完整流」）——span 在响应
   body 全部发出后（`http.response.body` 且 `more_body=False`）才结束。
3. **会话标识两路写入**：http 根 span 的 `session.id` 由本中间件自写
   （conversation_id 从路径/请求体解析）——引擎会话 ContextVar 在入口层
   还没有值，那一路由 `SessionIdSpanProcessor` 补（值同源）。

## 同 trace 挂接

本中间件把根 span 的 OTel Context 写入 `TraceCarrier`（ContextVar），
chain 根 span 在 rail `before_invoke` 里创建时经 OTel 的隐式 current context
自然挂为其子——协程链上 ContextVar 与 OTel Context 同源传播。
"""
from __future__ import annotations

import json
import logging
from typing import Any, Callable, Optional

from opentelemetry import trace
from opentelemetry.trace import SpanKind, Status, StatusCode

from agent_runtime.adapters.inbound.asgi_paths import route_path
from agent_runtime.adapters.inbound.trajectory.identity import conversation_id_of, resolve_identity
from agent_runtime.adapters.trajectory_context import (
    TraceCarrier,
    reset_carrier,
    set_carrier,
)

_logger = logging.getLogger(__name__)

#: 只拦截这两个前缀的业务路径（健康检查等运维面不产 span）。
_INTERCEPT_PREFIXES = ("/a2a", "/v1")

_BODY_SUMMARY_LIMIT = 4096

#: 请求体读取上限（字节）：全量入内存并复制一份回放，无上限是双倍内存的 DoS 敞口。
_BODY_READ_LIMIT = 1 * 1024 * 1024


class TraceRootMiddleware:
    """纯 ASGI 中间件：http.request SERVER 根 span。

    构造参数：
      tracer: 轨迹 provider 的 tracer（scope.name 固定）。
      filter_path: 可选路径谓词（默认拦截 /a2a 与 /v1 前缀）。
    """

    def __init__(
        self,
        app: Callable,
        *,
        tracer: trace.Tracer,
        filter_path: Optional[Callable] = None,
        agent_name: str = "",
        identity_lookup: Optional[Callable] = None,
        resolve_instance: Optional[Callable[[dict], tuple]] = None,
    ) -> None:
        self._app = app
        self._tracer = tracer
        self._filter_path = filter_path or (lambda p: p.startswith(_INTERCEPT_PREFIXES))
        #: 部署的 Agent 名（`openjiuwen.agent.name`，存量 otel_span_helper 的
        #: 同名属性词表；空则不写该属性）。REST 路径按 /agents/{agent}/ 解析优先。
        self._agent_name = agent_name
        #: 批二：③级快照/run 节点读回的可调用（装配层注入；
        #: 不给则标识归一只有 ①②④ 三级）。
        self._identity_lookup = identity_lookup
        #: 托管入口按请求作用域选实例（Feat-Func-037b §4.4.7）：`scope -> (代理名, 身份查找)`。
        #: 给了它，上面两项构造期固定值不再使用；不给（旧单实例入口）行为不变。
        self._resolve_instance = resolve_instance

    def __getattr__(self, name: str) -> Any:
        """透传下游 app 的属性（`state`/`routes` 等）。

        **没有它，开启轨迹 = 宿主全部既有集成点断裂**：`app.state.orchestrator`、
        `app.state.trajectory`（双入口共享 provider 的既定通道）、`agent_card`、
        `task_store` 等全部 AttributeError。经 `__dict__` 取 `_app`——
        `_app` 未就位时直接 AttributeError，不在 `__getattr__` 上递归。
        """
        app = self.__dict__.get("_app")
        if app is None:
            raise AttributeError(name)
        return getattr(app, name)

    async def __call__(self, scope: dict, receive: Callable, send: Callable) -> None:
        # 拦截面按去掉部署前缀的路由路径判（`route_path`）：带前缀部署下按含前缀的比，根跨度整条不产出。
        if scope.get("type") != "http" or not self._filter_path(route_path(scope)):
            await self._app(scope, receive, send)
            return

        # **兜底只覆盖「读体」这一步**：下游 app 一旦被进入，其异常（含 FastAPI
        # 发完 500 后的重抛）必须原样上抛——在这里回退重调 self._app 会把
        # 有副作用的请求处理**完整执行两次**，且第二次调用用的是已被消费过的
        # receive，真实服务器下永远等不到请求体。
        #
        # 已知取舍（fail-open）：读体超限时已消费的前若干 chunk 不会回放，
        # 下游读到的是从中间开始的残流（多半 JSON 解析失败）——比起静默打坏，
        # 这是把失败留给下游的既有 4xx 路径去表达，而不是中间件替它造一个 413。
        # 沿革见台账 NAR-0207。
        try:
            body = await _read_body(receive)
        except _BodyDisconnected:
            # W10：客户端断在半路时**不放行**——disconnect 已被本中间件消费，
            # 回放通道永远给不出完整体，下游会死等一个不可能到达的请求体。
            # 这里直接回 400（无轨迹），与「非法请求体」的对外语义一致。
            _logger.info("客户端在请求体传输中断开，直接回 400（无轨迹）")
            await _send_bad_request(send, "client disconnected during body transfer")
            return
        except _BodyReadFailed as exc:
            _logger.warning("TraceRootMiddleware 读请求体失败（%s），按无轨迹放行", exc)
            await self._app(scope, receive, send)
            return
        except Exception:  # noqa: BLE001  ——其余读体异常同样按无轨迹放行，请求不因此失败
            _logger.warning("TraceRootMiddleware 读请求体异常，按无轨迹放行", exc_info=True)
            await self._app(scope, receive, send)
            return

        await self._traced_call(scope, body, receive, send)

    async def _traced_call(self, scope: dict, body: bytes, receive: Callable, send: Callable) -> None:
        conversation_id = conversation_id_of(scope, body)

        # 批二：标识归一（唯一归一点）——①traceparent 真实续根 / ②③合成 remote
        # parent / ④降级生成带 degraded 标记。上游传入为唯一源。
        agent_name, identity_lookup = (
            self._resolve_instance(scope)
            if self._resolve_instance is not None
            else (self._agent_name, self._identity_lookup)
        )
        identity = await resolve_identity(
            scope, body, snapshot_lookup=identity_lookup
        )
        attributes = _request_attrs(scope, body, conversation_id, agent_name)
        if identity.degraded:
            attributes["trace.degraded"] = True

        # OTel 的 context 参数要的是 Context 容器而非 SpanContext——
        # 远端父须以 NonRecordingSpan 包一层（标准续根形态）。
        parent_context = (
            trace.set_span_in_context(trace.NonRecordingSpan(identity.parent_context))
            if identity.parent_context is not None
            else None
        )
        with self._tracer.start_as_current_span(
            "http.request",
            kind=SpanKind.SERVER,
            context=parent_context,
            attributes=attributes,
        ) as span:
            token = set_carrier(
                TraceCarrier(
                    otel_context=trace.set_span_in_context(span),
                    conversation_id=conversation_id,
                    trace_id=identity.trace_id,
                    degraded=identity.degraded,
                    parent_run_id=identity.parent_run_id,
                    # 租户标识进载体：执行树节点/审计快照的 tenantId 段全从这里取
                    # （task 对象本无租户字段）。缺它则 HTTP 两入口的全部记录落
                    # 空租户（审计侧汇聚到哨兵桶 "_"）。取值与 protocol_adapter
                    # 的回退路同源——`x-tenant-id` 请求头（ASGI 头是小写 bytes）。
                    tenant_id=_tenant_of(scope),
                )
            )
            stats = {"events": 0, "status": None, "completed": "unknown", "summary_written": False}
            wrapped_send = _wrap_send(send, span, stats)
            try:
                await self._app(scope, _replay_body(body, receive), wrapped_send)
            except Exception as exc:
                span.set_status(Status(StatusCode.ERROR))
                span.record_exception(exc)
                # **合并而非替换**：`_wrap_send` 已记到的 status/events 要留住，
                # 只补错误形态（整体替换会把已捕获的响应统计丢掉）。
                span.set_attribute("openjiuwen.http.response_summary",
                                   json.dumps({**_summary_of(stats),
                                               "completed": "error",
                                               "type": type(exc).__name__},
                                              ensure_ascii=False))
                stats["summary_written"] = True
                raise
            finally:
                reset_carrier(token)
                # **只在没写过时才写**——错误分支已写过错误摘要，无条件覆写会把它抹掉。
                if not stats["summary_written"]:
                    _write_response_summary(span, stats)


class _BodyReadFailed(Exception):
    """请求体读取失败（超限等）——按无轨迹放行，不进入追踪路径。"""


class _BodyDisconnected(_BodyReadFailed):
    """客户端在请求体传输中断开——直接回 400（回放通道给不出完整体，放行即死等）。"""


async def _send_bad_request(send: Callable, detail: str) -> None:
    """读体阶段直接回 400（无轨迹）——不经下游 app。"""
    payload = json.dumps({"error": detail}, ensure_ascii=False).encode("utf-8")
    await send({
        "type": "http.response.start",
        "status": 400,
        "headers": [(b"content-type", b"application/json"),
                    (b"content-length", str(len(payload)).encode("ascii"))],
    })
    await send({"type": "http.response.body", "body": payload, "more_body": False})


async def _read_body(receive: Callable) -> bytes:
    """读全量请求体（http.request 消息逐条收集）。

    两条防线：① **总量上限**——全量入内存还要复制一份回放，无上限的大 body
    是双倍内存的 DoS 敞口，超限即失败；② **`http.disconnect` 单独成类**——
    断在半截的体不能当完整体喂给下游，且 disconnect 已被本层消费，
    回放通道永远给不出完整体（调用方据此回 400 而非放行）。
    """
    chunks: list[bytes] = []
    total = 0
    while True:
        message = await receive()
        msg_type = message.get("type")
        if msg_type == "http.disconnect":
            raise _BodyDisconnected("客户端在请求体传输中断开")
        if msg_type != "http.request":
            break
        chunk = message.get("body", b"")
        total += len(chunk)
        if total > _BODY_READ_LIMIT:
            raise _BodyReadFailed(f"请求体超过 {_BODY_READ_LIMIT} 字节上限")
        chunks.append(chunk)
        if not message.get("more_body"):
            break
    return b"".join(chunks)


def _replay_body(body: bytes, receive: Callable) -> Callable:
    """构造回放用的 receive：先喂缓存的请求体，之后**委托原始通道**。

    **委托是硬要求，不是优化**（DEFECT-DFX-D1 实证）：下游 SSE 组件
    （sse_starlette）对每条流式响应起一个断连监听协程，循环
    `await receive()` 等 `http.disconnect`。回放通道若自给自足地永远
    返回空 `http.request`，监听协程拿到的是**立即返回的 await——不让出
    事件循环**，忙轮询占满 CPU，整个事件循环饿死：流式零帧、健康检查
    无响应、CLOSE_WAIT 堆积、优雅停机被卡死。
    原始通道只被 `_read_body` 消费到 `more_body=False` 为止，此后的
    disconnect 等消息仍在通道里，委托即透传。
    """
    sent = False

    async def _receive() -> dict:
        nonlocal sent
        if not sent:
            sent = True
            return {"type": "http.request", "body": body, "more_body": False}
        return await receive()

    return _receive


def _wrap_send(send: Callable, span: trace.Span, stats: dict) -> Callable:
    """包装 send 通道：统计事件数、捕获响应状态码、流结束标记。"""
    async def _send(message: dict) -> None:
        msg_type = message.get("type")
        if msg_type == "http.response.start":
            stats["status"] = message.get("status")
            span.set_attribute("http.status_code", message.get("status") or 0)
        elif msg_type == "http.response.body":
            body = message.get("body") or b""
            if body.strip():
                stats["events"] += 1
            if not message.get("more_body"):
                stats["completed"] = "finished"
        await send(message)

    return _send


def _summary_of(stats: dict) -> dict:
    """响应摘要的稳定键集。"""
    return {
        "status": stats.get("status"),
        "events": stats.get("events"),
        "completed": stats.get("completed"),
    }


def _write_response_summary(span: trace.Span, stats: dict) -> None:
    """写响应摘要（SSE 不做体缓存，口径限模式/事件计数/完成原因）。"""
    try:
        span.set_attribute(
            "openjiuwen.http.response_summary",
            json.dumps(_summary_of(stats), ensure_ascii=False),
        )
    except Exception:  # noqa: BLE001
        return


def _request_attrs(scope: dict, body: bytes, conversation_id: str, agent_name: str = "") -> dict:
    """根 span 的请求侧属性。"""
    attrs = {
        "http.request.method": scope.get("method", ""),
        "http.route": scope.get("path", ""),
    }
    if conversation_id:
        attrs["session.id"] = conversation_id
    name = agent_name or _agent_from_path(scope.get("path", ""))
    if name:
        attrs["openjiuwen.agent.name"] = name
    if body:
        attrs["openjiuwen.http.request_body"] = _body_summary(body)
    return attrs


def _agent_from_path(path: str) -> str:
    """REST 路径 `/v1/{project}/agents/{agent}/conversations/{conv}` 的 agent 段。"""
    parts = [p for p in path.split("/") if p]
    if "agents" in parts:
        idx = parts.index("agents")
        if idx + 1 < len(parts):
            return parts[idx + 1]
    return ""


def _body_summary(body: bytes) -> str:
    """请求体摘要：合法 JSON 原文（超界截断标记）。"""
    try:
        text = body.decode("utf-8", errors="replace")
        # 校验是合法 JSON 再承载；非法时只记形态标记，不把原始字节塞进属性
        parsed = json.loads(text)
        compact = json.dumps(parsed, ensure_ascii=False)
        if len(compact) > _BODY_SUMMARY_LIMIT:
            return compact[:_BODY_SUMMARY_LIMIT] + "...<truncated>"
        return compact
    except ValueError:  # UnicodeDecodeError 是 ValueError 子类，不并列（G.ERR.09）
        return json.dumps({"_non_json_body_bytes": len(body)}, ensure_ascii=False)


def _tenant_of(scope: dict) -> str:
    """请求头 `x-tenant-id`（ASGI headers 是小写 bytes 对）；缺省空串。

    **安全前提（部署侧义务）**：本 runtime 无认证层，租户标识只能是上游
    断言的转发值——前置网关必须按认证身份**覆写/清洗**该头（剥离客户端
    自带值再注入），与 `protocol_adapter` 的身份三项同一信任模型（上游
    Java `A2AProtocolAdapter` 同口径）。直连暴露的部署不得把它当安全边界；
    它界定的是审计/执行树记录的归属段，不是授权依据。
    """
    for name, value in scope.get("headers") or []:
        if name == b"x-tenant-id":
            return value.decode("utf-8", errors="replace")
    return ""
