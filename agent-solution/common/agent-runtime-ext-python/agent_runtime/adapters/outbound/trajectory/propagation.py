# coding: utf-8

"""出站 traceparent 注入（DFX-001 批二）：W3C 链路标识随远端调用传出。

## 注入缝在哪里

runtime 不持有远端 A2A 调用的 HTTP 客户端——a2a-sdk Client 的 httpx_client
由宿主注入（`bootstrap/remote_wiring.py` 的 `build_remote_coordinator`）。注入设计：为宿主注入的
httpx_client 附加 `request` event hook，从轨迹载体按 key 取归一后的 trace_id，
生成 W3C `traceparent` 写入 header。

## 批成员 key 的获取不做字符串反解

组合 contextId（`{conv}_{batchId}_{toolCallId}`）的分段不可靠（单成员不派生、
batchId 是 uuid4().hex 无连字符、toolCallId 可含下划线）。改为**派发时登记
副索引**：本模块提供 `PropagationIndex`，member 调用发起时已知
`conversationId + toolCallId` 与派生 contextId 两端，登记映射供 event hook
按请求体 `params.message.contextId` 直查；查不到则不注入（不阻断调用）。

## traceparent 的 span_id 从哪来

header 的 span_id 必须是**当前活跃 span**（本侧 dispatch span）的 id——
下游续根后，它的 chain 会挂在我方 dispatch span 下，树才接得上。
event hook 触发时读取 OTel current span 的 SpanContext；读不到
（非 span 上下文）则不注入——宁可不发，不发伪造父子。
"""
from __future__ import annotations

import json
import logging
from typing import Any

from opentelemetry import trace

_logger = logging.getLogger(__name__)


class PropagationIndex:
    """派发时登记的传播副索引：contextId（含派生组合键）→ (trace_id, parent_run_id)。

    **进程内、有界**：容量 256，逐出最旧（与仓内 BoundedWaitingRegistry 同形态）。
    """

    def __init__(self, capacity: int = 256) -> None:
        self._capacity = capacity
        self._entries: dict[str, tuple] = {}
        #: 出站 hook 缓存（`traceparent_hook` 的 get-or-create 落点）。
        self._hook: Any = None

    def register(self, context_id: str, trace_id: str, parent_run_id: str = "") -> None:
        if not context_id or not trace_id:
            return
        if context_id in self._entries:
            self._entries[context_id] = (trace_id, parent_run_id)
            return
        if len(self._entries) >= self._capacity:
            oldest = next(iter(self._entries))
            self._entries.pop(oldest, None)
            _logger.warning("传播副索引已满，逐出最旧条目（%s）", oldest)
        self._entries[context_id] = (trace_id, parent_run_id)

    def lookup(self, context_id: str) -> str:
        entry = self._entries.get(context_id)
        return entry[0] if entry else ""

    def lookup_entry(self, context_id: str) -> tuple:
        """(trace_id, parent_run_id)；查不到返回 ("", "")。"""
        return self._entries.get(context_id) or ("", "")

    def message_metadata_for(self, context_id: str) -> dict:
        """出站消息要带的元数据：登记了父 run 时为 `{"parent_run_id": …}`，否则空。

        X9：parent_run_id 随报文体传出（A2A message metadata 约定键），下游中间件归一时读回、把自己的
        run 节点挂到正确的父节点下；header 面没有它的位置（W3C 只定义 trace/span 标识）。由远端客户端
        在构造请求时写进消息（`RemoteAgentClient` 的 `message_metadata_for`），不在 httpx 钩子里改体。
        """
        _, parent_run_id = self.lookup_entry(context_id)
        return {"parent_run_id": parent_run_id} if parent_run_id else {}

    def traceparent_hook(self) -> Any:
        """本索引对应的出站 hook（按索引只建一次——幂等的正确形态）。

        `hook not in request_hooks` 比的是对象身份，每次新建永远判「不在」，
        重复 attach 会挂出一串身份不同、行为相同的 hook。缓存放
        在索引上是因为 hook 的生命周期与索引一致（门禁 G.CLS.11：调用方
        不经私有面读写 `_hook`）。沿革见台账 NAR-0426。
        """
        hook = self._hook
        if hook is None:
            hook = make_traceparent_hook(self)
            self._hook = hook
        return hook


def make_traceparent_hook(index: PropagationIndex) -> Any:
    """产出 httpx `request` event hook：按请求体反解 contextId → 注入 traceparent。

    用法：`httpx_client.event_hooks["request"].append(make_traceparent_hook(index))`
    或由装配层在宿主注入的 httpx_client 上注册（`remote_wiring.py`）。
    """

    async def _hook(request: Any) -> None:
        try:
            context_id = _context_id_of_request(request)
            if not context_id:
                return
            trace_id = index.lookup(context_id)
            if not trace_id:
                # W9：未登记的出站调用要可见——登记路径（member_caller 派发点）
                # 没跑到时链路标识静默缺失，下游全部降级生成新 trace（断链形态），
                # 没有这条 WARN 时两侧各自看都正常。
                _logger.warning(
                    "传播副索引未命中（contextId=%s）——本次出站不注入 traceparent，"
                    "下游将降级生成新 trace", context_id,
                )
                return
            span_context = trace.get_current_span().get_span_context()
            if span_context is None or not span_context.is_valid:
                return
            request.headers["traceparent"] = (
                f"00-{span_context.trace_id:032x}-{span_context.span_id:016x}-"
                f"{int(span_context.trace_flags):02x}"
            )
        except Exception:  # noqa: BLE001  ——注入失败不阻断出站调用
            _logger.warning("traceparent 注入失败（本次出站不带链路标识）", exc_info=True)

    return _hook


def _context_id_of_request(request: Any) -> str:
    """从 JSON-RPC 请求体反解 `params.message.contextId`。"""
    try:
        body = request.content
        if isinstance(body, (bytes, bytearray)):
            body = body.decode("utf-8")
        payload = json.loads(body)
        message = (payload.get("params") or {}).get("message") or {}
        return str(message.get("contextId") or message.get("context_id") or "")
    except Exception:  # noqa: BLE001
        return ""


def attach_traceparent(httpx_client: Any, index: PropagationIndex) -> Any:
    """在宿主注入的 httpx_client 上挂 traceparent 注入 hook（幂等）。

    幂等的正确形态：hook 对象按索引只建一次（`PropagationIndex.traceparent_hook`
    缓存复用）——`hook not in request_hooks` 比的是对象身份，每次新建永远判
    「不在」，重复 attach 会挂出一串身份不同、行为相同的 hook。
    宿主自配 hooks 时**追加不覆盖**；客户端不支持 event_hooks 时 WARN 跳过。沿革见台账 NAR-0427。
    """
    hook = index.traceparent_hook()
    try:
        hooks = getattr(httpx_client, "event_hooks", None)
        if hooks is None:
            # httpx.AsyncClient 的 event_hooks 是构造参数——运行期挂在
            # `_event_hooks` 上（私有但稳定）；没有则 WARN 放弃。
            hooks = getattr(httpx_client, "_event_hooks", None)
        if hooks is None:
            _logger.warning("httpx 客户端无 event_hooks 入口，traceparent 注入未生效")
            return httpx_client
        request_hooks = hooks.setdefault("request", [])
        if hook not in request_hooks:
            request_hooks.append(hook)
    except Exception:  # noqa: BLE001
        _logger.warning("traceparent hook 挂载失败（出站不受影响）", exc_info=True)
    return httpx_client
