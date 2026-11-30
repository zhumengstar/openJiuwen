# coding: utf-8

"""出站 span 装饰器（DFX-001 批一）：`sub_agent.dispatch` 与 `service.versatile_adapter`。

version-scope DFX-001 的执行轨迹树契约：`sub_agent.dispatch` span 必须携带子 Agent
标识与关联信息（实体标识、上下文标识、子任务标识等），使子 Agent 执行可与主 Agent
的该次调用关联；`service.versatile_adapter` 携带派发模式/查询意图/状态/耗时。

## 挂点为什么在调用协程侧

两处出站都在**请求协程链**上开 span（父=当前 tool/chain span，OTel current
context 在协程链上自然可得）；远端批次的异步回调线程不开 span（回调认领是
存储事件，不是调用）。

## 故障隔离的正确形态（易错点）

**只有「开 span 失败」才走无 span 的旁路；出站调用自身的异常永远原样上抛**。
把两种异常混在一个 except 里、失败再跑一遍无 span 路径，会把出站调用
**重复执行一次**——远端是有副作用的，重复调用不可接受。
span 属性构造（碰宿主/目录对象）在隔离伞下退最小属性集——它不是
「开 span 失败」，中止出站更不允许。

## 装配点

- `sub_agent.dispatch`：`bootstrap/remote_wiring.py` 的 `build_remote_coordinator`
  产出 coordinator 后、交给 member_caller 之前包上（`wrap_remote_call`）。
- `service.versatile_adapter`：`bootstrap/trajectory.py` 在宿主注入 versatile
  handler 时经可选包装参数包上（`wrap_versatile_stream`）。
"""
from __future__ import annotations

import asyncio
import logging
import time
from typing import Any, AsyncIterator, Callable, NamedTuple, Optional

from opentelemetry import trace
from opentelemetry.trace import SpanKind, Status, StatusCode

from agent_runtime.adapters.trajectory_context import get_carrier

_logger = logging.getLogger(__name__)


class _DispatchCall(NamedTuple):
    """`sub_agent.dispatch` 出站一次调用的参数包（门禁 G.FNM.03：参数具名封装）。

    调用点把被装饰函数、调用标识、透传参数与目录装配一次，`_dispatch_stream`
    内消费；`directory` 缺省为空（span 的 entity_name/url 两属性随之缺省）。
    """

    call_fn: Callable
    agent_id: str
    message: str
    kwargs: dict
    directory: Any = None


def wrap_remote_call(tracer: trace.Tracer, directory: Any = None) -> Callable:
    """产出 `RemoteCallCoordinator.call` 的装饰器：`sub_agent.dispatch` [CLIENT]。

    用法：`coordinator.call = wrap_remote_call(tracer, directory)(coordinator.call)`
    ——包装是行为全透传的：同签名、同返回形态（异步迭代器）。

    参数 directory：远端目录（`RemoteAgentDirectory`），取 entity_name 与
    sub_agent_url——存量 `otel_span_helper.start_sub_agent_dispatch_span`
    的属性词表（`openjiuwen.subagent.*`）对齐所需；不给则这两属性缺省。
    """

    def _decorator(call_fn: Callable) -> Callable:
        def _wrapped(agent_id: str, message: str, **kwargs: Any) -> AsyncIterator:
            call = _DispatchCall(call_fn, agent_id, message, kwargs, directory)
            return _dispatch_stream(tracer, call)

        return _wrapped

    return _decorator


async def _dispatch_stream(tracer: trace.Tracer, call: "_DispatchCall") -> AsyncIterator:
    call_fn = call.call_fn
    agent_id = call.agent_id
    message = call.message
    kwargs = call.kwargs
    directory = call.directory
    started = time.monotonic()
    # **属性构造也在故障隔离伞下**：它碰外部对象（directory 条目、session_context
    # 形态），构造期异常发生在出站调用发起之前——不兜住会把整次有副作用的
    # 调用中止在埋点手里（模块文档只承认「开 span 失败」一种旁路是漏了这一类）。
    # 构造失败退最小属性集（调用标识两键），span 照开、调用照发。
    try:
        attrs = {
            "openjiuwen.subagent.entity_id": agent_id or "",
            "openjiuwen.subagent.query": (message or "")[:512],
            "openjiuwen.subagent.context_id": str(kwargs.get("context_id") or ""),
        }
        entry = directory.get(agent_id) if directory is not None else None
        if entry is not None:
            if getattr(entry, "name", ""):
                attrs["openjiuwen.subagent.entity_name"] = entry.name
            if getattr(entry, "url", ""):
                attrs["openjiuwen.subagent.sub_agent_url"] = entry.url
        session_context = kwargs.get("session_context") or {}
        sub_task_path = session_context.get("sub_task_path")
        if sub_task_path:
            attrs["openjiuwen.subagent.sub_task_path"] = (
                "/".join(str(p) for p in sub_task_path)
                if isinstance(sub_task_path, (list, tuple)) else str(sub_task_path)
            )
    except Exception:  # noqa: BLE001
        _logger.warning("sub_agent.dispatch 属性构造失败，退最小属性集", exc_info=True)
        attrs = {
            "openjiuwen.subagent.entity_id": agent_id or "",
            "openjiuwen.subagent.query": (message or "")[:512],
        }
    span_cm = _open_span(tracer, "sub_agent.dispatch", attrs)
    if span_cm is None:
        async for chunk in call_fn(agent_id, message, **kwargs):
            yield chunk
        return

    # **子任务标识随流捕获后补写**：远端在受理时才分配标识（随首个事件到达，
    # 经 `on_remote_task_id` 观察者回调传回）——开 span 时它还不存在。
    with span_cm as span:
        error: Optional[BaseException] = None
        #: 异常对象是否可 record——Exception 之外的 BaseException（键盘中断、
        #: 进程退出类）标错但不记录异常对象（门禁 G.ERR.11：不字面引用它们，
        #: 用 Exception/BaseException 分层天然区分）。
        recordable = False
        cancelled = False
        original_notify = kwargs.get("on_remote_task_id")

        def _notify_and_record(remote_task_id: str) -> None:
            try:
                if remote_task_id:
                    span.set_attribute("openjiuwen.subagent.remote_task_id", remote_task_id)
            except Exception:  # noqa: BLE001
                pass
            if callable(original_notify):
                original_notify(remote_task_id)

        if callable(original_notify):
            kwargs = {**kwargs, "on_remote_task_id": _notify_and_record}
        try:
            async for chunk in call_fn(agent_id, message, **kwargs):
                yield chunk
        except (GeneratorExit, asyncio.CancelledError):
            # **提前收尾/协作式取消不是失败**（`agentcore/handler.py` 的取消语义注释同口径）
            cancelled = True
            raise
        except Exception as exc:  # noqa: BLE001  ——出站异常原样上抛，只在 span 上留痕
            error = exc
            recordable = True
            raise
        except BaseException as exc:  # noqa: BLE001  ——进程级中止：标错但不记录异常对象
            error = exc
            raise
        finally:
            span.set_attribute("openjiuwen.subagent.elapsed_ms", int((time.monotonic() - started) * 1000))
            if error is not None:
                span.set_status(Status(StatusCode.ERROR))
                span.set_attribute("openjiuwen.subagent.state", "error")
                if recordable:
                    span.record_exception(error)
            elif cancelled:
                span.set_attribute("openjiuwen.subagent.state", "cancelled")
            else:
                span.set_attribute("openjiuwen.subagent.state", "done")


def wrap_versatile_stream(tracer: trace.Tracer) -> Callable:
    """产出 `VersatileAgentHandler._stream` 的装饰器：`service.versatile_adapter` [CLIENT]。

    用法：`handler._stream = wrap_versatile_stream(tracer)(handler._stream)`
    ——包装是行为全透传的：同签名、同返回形态（异步迭代器）。
    """

    def _decorator(stream_fn: Callable) -> Callable:
        async def _wrapped(request: Any) -> AsyncIterator:
            started = time.monotonic()
            # 属性词表对齐存量 `otel_span_helper.start_versatile_adapter_span`：
            # dispatch_mode/query_intent/session.id 为存量核心三件套；
            # state/elapsed_ms 是 version-scope :68 额外要求的「状态/耗时」。
            #
            # **存量的 query_description 不写**：它的取值源是 EDP delegate 事件的
            # `task_description`——EDP 业务字段，通用 runtime 的 versatile 代理
            # 没有该输入源，version-scope :68 的词表也不含它（读不到则不写，
            # 不拿 query_intent 顶充）。
            #
            # **属性构造在故障隔离伞下**（`last_user_query()` 是宿主对象的方法，
            # 它抛异常发生在出站发起之前——不兜住会中止整次调用）。
            try:
                attrs = {
                    "openjiuwen.va.dispatch_mode": "single",
                    "openjiuwen.va.query_intent": (request.last_user_query() or "")[:512]
                    if hasattr(request, "last_user_query") else "",
                }
            except Exception:  # noqa: BLE001
                _logger.warning("service.versatile_adapter 属性构造失败，退最小属性集", exc_info=True)
                attrs = {"openjiuwen.va.dispatch_mode": "single"}
            carrier = get_carrier()
            if carrier is not None and carrier.conversation_id:
                attrs["session.id"] = carrier.conversation_id
            span_cm = _open_span(tracer, "service.versatile_adapter", attrs)
            if span_cm is None:
                async for chunk in stream_fn(request):
                    yield chunk
                return

            with span_cm as span:
                error: Optional[BaseException] = None
                recordable = False  # Exception 之外的 BaseException 标错不记录（G.ERR.11）
                cancelled = False
                try:
                    async for chunk in stream_fn(request):
                        yield chunk
                except (GeneratorExit, asyncio.CancelledError):
                    cancelled = True
                    raise
                except Exception as exc:  # noqa: BLE001
                    error = exc
                    recordable = True
                    raise
                except BaseException as exc:  # noqa: BLE001  ——进程级中止：标错但不记录异常对象
                    error = exc
                    raise
                finally:
                    span.set_attribute("openjiuwen.va.elapsed_ms", int((time.monotonic() - started) * 1000))
                    if error is not None:
                        span.set_status(Status(StatusCode.ERROR))
                        span.set_attribute("openjiuwen.va.state", "error")
                        if recordable:
                            span.record_exception(error)
                    elif cancelled:
                        span.set_attribute("openjiuwen.va.state", "cancelled")
                    else:
                        span.set_attribute("openjiuwen.va.state", "done")

        return _wrapped

    return _decorator


def _open_span(tracer: trace.Tracer, name: str, attributes: dict) -> Optional[Any]:
    """开 span 的上下文管理器；开失败返回 None（调用方走无 span 旁路）。

    **只兜「开」这一下**——span 打开后，被装饰调用的异常不经这里。
    """
    try:
        return tracer.start_as_current_span(name, kind=SpanKind.CLIENT, attributes=attributes)
    except Exception:  # noqa: BLE001
        _logger.warning("%s span 开启失败（出站照常以无轨迹进行）", name, exc_info=True)
        return None
