# coding: utf-8

"""链路标识归一（DFX-001 批二）：W3C traceparent 解析与四级提取。

## 单源纪律

**上游传入为唯一源**（version-scope DFX-001 的 MUST）——入口不得在上游已传入时
另行生成。提取只有一个归一点（本模块），通道内不再各自解析：

| 级 | 来源 | 形态 |
|---|---|---|
| ① | `traceparent` header（W3C） | **真实 remote parent**——span 树跨进程续根 |
| ② | 报文约定 trace 键（A2A message metadata / REST body-headers 词表） | 业务 trace_id；**合成 remote parent**（见下） |
| ③ | 按 contextId 查会话快照复用首轮 trace_id；miss 则按 taskId 读回执行树首轮节点 `runtime:run:{taskId}#1` | 同上 |
| ④ | 降级生成（W3C 32 位小写 hex）+ 降级标记 | 新 trace + degraded=true |

## 合成 remote parent（三选一的裁定）

②③的来源只有 trace_id、没有 span_id——合法的 W3C remote parent 无法构造
（span_id 须为非零 16 位 hex，无法从 trace_id 推出），而要求上游携带完整
traceparent 越出了我们能把控的边界。故取**合成 remote parent**：
以归一后的 trace_id + 合成的非零 span_id（is_remote=True）构造父 SpanContext——
本侧 span 与上游落在同一 trace，下游按 trace_id 聚合不受影响；
代价是 parent_span_id 指向上游某个未知 span（可能悬空），
属可观测性损耗而非正确性问题（与 bus 入口同一裁定）。

④降级生成的 trace_id 是本地新 trace（degraded=true 供审计区分），
同样以合成父形态表达——父不存在这件事由 degraded 标记承担，不再额外悬空。
"""
from __future__ import annotations

import logging
import re
import secrets
from typing import Callable, Optional

from opentelemetry.trace import SpanContext, TraceFlags, TraceState

_logger = logging.getLogger(__name__)

_TRACEPARENT_RE = re.compile(
    r"^[\da-f]{2}-([\da-f]{32})-([\da-f]{16})-([\da-f]{2})$"
)

#: REST 侧约定 trace 键词表（并入既有 `_extract_trace_id` 的词表——
#: 解析动作收编到本归一点，通道内不再各自为政）。
REST_TRACE_KEYS = ("trace_id", "traceid", "x-trace-id", "x-request-id")


def parse_traceparent(header: str) -> Optional[SpanContext]:
    """解析 W3C traceparent header；非法返回 None（视为无上游标识，走降级）。

    形态：`{version}-{trace_id}-{span_id}-{flags}`，trace_id 32 位小写 hex、
    span_id 16 位小写 hex；全零 trace_id/span_id 非法（W3C 规范）。
    """
    if not header:
        return None
    match = _TRACEPARENT_RE.match(header.strip())
    if match is None:
        _logger.warning("traceparent 非法格式（%s），按无上游标识降级", header[:64])
        return None
    trace_hex, span_hex, flags_hex = match.groups()
    if trace_hex == "0" * 32 or span_hex == "0" * 16:
        return None
    return SpanContext(
        trace_id=int(trace_hex, 16),
        span_id=int(span_hex, 16),
        is_remote=True,
        trace_flags=TraceFlags(int(flags_hex, 16)),
        trace_state=TraceState(),
    )


def synthesize_remote_parent(trace_id_hex: str) -> Optional[SpanContext]:
    """由 trace_id 合成 remote parent（②③级来源只有 trace_id 时使用）。

    span_id 随机生成非零 16 位 hex——**父是悬空的**，如实登记：
    下游按 trace_id 聚合不受影响，按 parent_span_id 精确寻父会落空。

    **非 hex 的业务标识**（存量 trace_id 是任意字符串，如 `biz-trace-9`）：
    取其 SHA-256 前 32 位 hex 作 OTel trace_id——**确定性**（同标识同 trace），
    原值仍由 carrier 与 `openjiuwen.trace.id` 属性承载，不因映射丢失。
    """
    cleaned = (trace_id_hex or "").strip().lower().replace("-", "")
    if not cleaned or set(cleaned) == {"0"}:
        return None
    if re.fullmatch(r"[\da-f]{1,32}", cleaned):
        ot_trace_id = int(cleaned.zfill(32), 16)
    else:
        import hashlib

        digest = hashlib.sha256(trace_id_hex.encode("utf-8")).hexdigest()
        ot_trace_id = int(digest[:32], 16)
    if ot_trace_id == 0:
        return None
    return SpanContext(
        trace_id=ot_trace_id,
        span_id=secrets.randbits(64) or 1,
        is_remote=True,
        trace_flags=TraceFlags(TraceFlags.SAMPLED),
        trace_state=TraceState(),
    )


def generate_trace_id() -> str:
    """降级生成：W3C 格式 32 位小写 hex。"""
    return f"{secrets.randbits(128):032x}"


class Identity:
    """归一结果：trace_id、父上下文（真实或合成）、降级标记、来源、父 run_id。"""

    __slots__ = ("trace_id", "parent_context", "degraded", "source", "parent_run_id")

    def __init__(self, *, trace_id: str, parent_context: Optional[SpanContext],
                 degraded: bool, source: str, parent_run_id: str = "") -> None:
        self.trace_id = trace_id
        self.parent_context = parent_context
        self.degraded = degraded
        self.source = source
        #: X9：上游经报文 metadata 传出的父 run_id（下游 run 节点按它挂父）。
        #: 只有 ② 级来源可能带它；其余级恒空串。
        self.parent_run_id = parent_run_id


def _trace_id_from_headers(headers: dict) -> str:
    """②级：REST 词表从头取（小写键）。"""
    lowered = {str(k).lower(): v for k, v in (headers or {}).items()}
    for key in REST_TRACE_KEYS:
        value = lowered.get(key)
        if value:
            return str(value)
    return ""


def _trace_id_from_body(body: bytes) -> str:
    """②级：报文体的 trace 约定键（两条词表，A2A 优先）。

    1. **A2A JSON-RPC**：`params.message.metadata` / `params.metadata` 的约定键
       （`trace_id`/`traceId`）；
    2. **REST body 顶层四键**（`trace_id`/`traceid`/`x-trace-id`/`x-request-id`）——
       存量 `_extract_trace_id` 的主形态就是 body 顶层（`mobile_bank.py` 的词表
       body 优先、headers 次之）；漏掉它会让按存量形态携带的 REST 请求在归一点
       断链（H-1：② 落空 → ④ 降级生成，上游唯一源 MUST 被违反）。
    """
    metadata = _body_metadata(body)
    value = metadata.get("trace_id") or metadata.get("traceId") or ""
    if value:
        return str(value)
    top = _body_top_level(body)
    for key in REST_TRACE_KEYS:
        hit = top.get(key)
        if hit:
            return str(hit)
    return ""


def _body_top_level(body: bytes) -> dict:
    """REST body 顶层对象；非 JSON/非对象返回空 dict。"""
    if not body:
        return {}
    try:
        import json

        parsed = json.loads(body.decode("utf-8"))
        return parsed if isinstance(parsed, dict) else {}
    except ValueError:  # UnicodeDecodeError 是 ValueError 子类，不并列（G.ERR.09）
        return {}


def _parent_run_id_from_body(body: bytes) -> str:
    """X9：A2A body metadata 的 `parent_run_id`（上游 hook 侧改写注入）。"""
    return str(_body_metadata(body).get("parent_run_id") or "")


def _body_metadata(body: bytes) -> dict:
    if not body:
        return {}
    try:
        import json

        rpc = json.loads(body.decode("utf-8"))
        params = rpc.get("params") or {}
        message = params.get("message") or {}
        metadata = message.get("metadata") or params.get("metadata") or {}
        return metadata if isinstance(metadata, dict) else {}
    except (ValueError, AttributeError):
        return {}


async def resolve_identity(
    scope: dict,
    body: bytes,
    *,
    snapshot_lookup: Optional[Callable] = None,
) -> Identity:
    """四级归一提取（唯一归一点）。

    参数 snapshot_lookup：③级快照/run 节点读回的可调用
        `async (context_id: str, task_id: str) -> str`（返回 trace_id 或空串），
        由装配层注入（会话快照 + TrajectoryStore 的组合）；不给则 ③ 级直接落空。
    """
    headers = {str(k).lower(): str(v) for k, v in (scope.get("headers") or [])}
    # ASGI headers 是 [(name: bytes, value: bytes)] 形态
    if scope.get("headers") and isinstance(next(iter(scope["headers"]), (b"", b""))[0], bytes):
        headers = {
            k.decode("latin-1").lower(): v.decode("latin-1")
            for k, v in scope["headers"]
        }

    # ① traceparent header（真实 remote parent）
    # X9：parent_run_id 走报文 metadata（header 面无它的位置），与 trace 来源
    # 是哪一级无关——上游 hook 注入 traceparent 的同一跳也会改写体带上它。
    parent_run_id = _parent_run_id_from_body(body)
    parent = parse_traceparent(headers.get("traceparent", ""))
    if parent is not None:
        return Identity(
            trace_id=f"{parent.trace_id:032x}",
            parent_context=parent,
            degraded=False,
            source="traceparent",
            parent_run_id=parent_run_id,
        )

    # ② 报文约定 trace 键（合成 remote parent）
    trace_id = _trace_id_from_headers(headers) or _trace_id_from_body(body)
    if trace_id:
        return Identity(
            trace_id=trace_id,
            parent_context=synthesize_remote_parent(trace_id),
            degraded=False,
            source="metadata",
            parent_run_id=parent_run_id,
        )

    # ③ 快照 / run 节点读回复用
    if snapshot_lookup is not None:
        context_id = conversation_id_of(scope, body)
        task_id = _task_id_of(body)
        try:
            reused = await snapshot_lookup(context_id, task_id)
        except Exception:  # noqa: BLE001  ——读回失败按降级处理，不阻断请求
            _logger.warning("trace_id 快照读回失败，按降级生成", exc_info=True)
            reused = ""
        if reused:
            return Identity(
                trace_id=reused,
                parent_context=synthesize_remote_parent(reused),
                degraded=False,
                source="snapshot",
            )

    # ④ 降级生成 + 降级标记
    generated = generate_trace_id()
    _logger.info("无上游链路标识，降级生成 trace_id（degraded）")
    return Identity(
        trace_id=generated,
        parent_context=synthesize_remote_parent(generated),
        degraded=True,
        source="degraded",
    )


def conversation_id_of(scope: dict, body: bytes) -> str:
    """会话标识：REST 从路径段取；A2A 从 JSON-RPC body 的 `params.message.contextId` 取。身份解析与链路根中间件共用。"""
    path = scope.get("path", "")
    parts = [p for p in path.split("/") if p]
    if "conversations" in parts:
        idx = parts.index("conversations")
        if idx + 1 < len(parts):
            return parts[idx + 1]
    if body:
        try:
            import json

            rpc = json.loads(body.decode("utf-8"))
            message = (rpc.get("params") or {}).get("message") or {}
            return str(message.get("contextId") or message.get("context_id") or "")
        except (ValueError, AttributeError):
            return ""
    return ""


def _task_id_of(body: bytes) -> str:
    """A2A body 的 taskId（③级 run 节点读回的定位键；REST 无 taskId 概念）。"""
    if not body:
        return ""
    try:
        import json

        rpc = json.loads(body.decode("utf-8"))
        message = (rpc.get("params") or {}).get("message") or {}
        return str(message.get("taskId") or message.get("task_id") or "")
    except (ValueError, AttributeError):
        return ""
