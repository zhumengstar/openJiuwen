"""可选业务链路追踪。

评审裁决：
- 原文是"OTel 至少可选接口与正确父子 span；未配外部导出明确 noop"；
- 外部 Collector 非目标：不部署外部平台、不上传客户原文；
- 下一步做最小可选 tracing 接口和业务接线、默认 noop，用本地捕获器
  证明请求→Agent→工具关联、开关和字段脱敏；不强制以引入某个 SDK 为
  唯一实现方式。

实现口径：
- Tracer 协议（start_span/end_span），两个实现：
  * NoopTracer（默认 CDP_TRACING 缺省）：零开销直通，spans 恒空，
    mode="noop"（明确 noop，不冒充已采集）；
  * InMemoryTracer（CDP_TRACING=local）：进程内捕获器，span 树保留
    parent_id → span_id 父子关联，供测试/演示验证关联正确性；
- 字段脱敏：span 名称只允许白名单前缀（api./agent./tool./worker.）；
  attributes 只接受标量且键经过白名单（customer_id/actor/run_id/
  purpose/duration_ms/status/error_category），value 过长/含敏感键
  （quote/token/password/secret）直接丢弃；
- 接线：agent 运行（api.agent → runtime → 工具调用）与 worker 埋点
  start_span 嵌套，parent 由 with 语句自然形成；
- 不导出任何数据到外部（无 Collector/无网络出域）。
"""

from __future__ import annotations

import uuid
from collections.abc import Iterator
from contextlib import contextmanager
from contextvars import ContextVar
from dataclasses import dataclass, field

# span 名称白名单前缀（业务接线点声明式声明，防任意字符串携带敏感内容）
_SPAN_NAME_PREFIXES = ("api.", "agent.", "tool.", "worker.", "retention.")
# 属性键白名单（脱敏：quote/token/password/secret/key 一律拒绝）
_ATTR_KEY_WHITELIST = {
    "customer_id",
    "actor",
    "run_id",
    "purpose",
    "duration_ms",
    "status",
    "error_category",
    "predicate",
    "category",
    "tool_name",
}
_SENSITIVE_KEY_PARTS = ("quote", "token", "password", "secret", "key", "raw_text", "content")


def _safe_name(name: str) -> str:
    n = (name or "").strip()
    if not any(n.startswith(p) for p in _SPAN_NAME_PREFIXES):
        return "span.unnamed"
    return n[:80]


def _safe_attrs(attrs: dict | None) -> dict:
    out: dict[str, str | int | float | bool] = {}
    for k, v in (attrs or {}).items():
        if k not in _ATTR_KEY_WHITELIST:
            continue
        if any(part in k.lower() for part in _SENSITIVE_KEY_PARTS):
            continue
        if isinstance(v, (str, int, float, bool)):
            out[k] = v if not isinstance(v, str) else v[:120]
    return out


@dataclass
class SpanRecord:
    """本地捕获的 span（父子关联由 parent_id → span_id 表达）。"""

    span_id: str
    parent_id: str | None
    name: str
    attrs: dict = field(default_factory=dict)
    error: str | None = None


class NoopTracer:
    """默认 noop：不采集不导出（未配外部导出的明确合同）。"""

    mode = "noop"

    @contextmanager
    def span(self, name: str, attrs: dict | None = None) -> Iterator[None]:
        yield None

    @staticmethod
    def export_summary() -> dict:
        return {"mode": "noop", "spans": 0, "note": "未配置外部导出：明确 noop，不采集不导出"}


class InMemoryTracer:
    """本地捕获器（CDP_TRACING=local）：父子关联验证/测试，不出域。

    span 栈用
    contextvars 隔离——并发请求/异步任务各自持有独立栈，父子关系不
    跨上下文串线（原实现 _stack 为实例字段，多请求同进程并发时 parent
    取到另一请求的 span id）。spans 列表仍共享（本地捕获器语义）。
    """

    mode = "local"
    MAX_SPANS = 500

    # 每个执行上下文（请求/异步任务）独立的 span 栈
    _ctx_stack: ContextVar[list[str] | None] = ContextVar("cdp_tracing_span_stack", default=None)

    def __init__(self) -> None:
        self.spans: list[SpanRecord] = []

    @staticmethod
    def _current_stack() -> list[str]:
        stack = InMemoryTracer._ctx_stack.get()
        if stack is None:
            stack = []
            InMemoryTracer._ctx_stack.set(stack)
        return stack

    @contextmanager
    def span(self, name: str, attrs: dict | None = None) -> Iterator[SpanRecord]:
        span_id = uuid.uuid4().hex[:16]
        stack = self._current_stack()
        parent_id = stack[-1] if stack else None
        record = SpanRecord(span_id=span_id, parent_id=parent_id, name=_safe_name(name), attrs=_safe_attrs(attrs))
        if len(self.spans) < self.MAX_SPANS:
            self.spans.append(record)
        # push 后立即把新栈 set 回当前上下文——asyncio.gather 的
        # 子任务复制 ContextVar 值（同一 list 对象）但 Task 边界不回写，
        # 必须用值语义（新 list）让并发任务各自的 push/pop 互不可见。
        InMemoryTracer._ctx_stack.set([*stack, span_id])
        try:
            yield record
        except Exception as exc:  # noqa: BLE001 —— 记录错误类别不记原文
            record.error = type(exc).__name__
            raise
        finally:
            # 弹回本上下文的值语义栈（copy-on-write，不再共享同一 list）
            cur = InMemoryTracer._ctx_stack.get() or []
            if span_id in cur:
                cur = [s for s in cur if s != span_id]
            InMemoryTracer._ctx_stack.set(cur)

    def export_summary(self) -> dict:
        """导出摘要（本地）：树结构 + 父子关联统计。"""
        tree: dict[str, list[str]] = {}
        for s in self.spans:
            tree.setdefault(s.parent_id or "ROOT", []).append(s.span_id)
        children_counts = {s.span_id: len(tree.get(s.span_id, [])) for s in self.spans}
        linked = sum(1 for s in self.spans if s.parent_id and any(p.span_id == s.parent_id for p in self.spans))
        return {
            "mode": "local",
            "spans": len(self.spans),
            "parent_child_links": linked,
            "roots": [s.span_id for s in self.spans if s.parent_id is None],
            "tree": tree,
            "children_counts": children_counts,
            "names": [s.name for s in self.spans],
            "note": "本地捕获器：仅供验证父子关联与脱敏，不导出到任何外部目的地",
        }

    def clear(self) -> None:
        self.spans.clear()
        InMemoryTracer._ctx_stack.set(None)


_TRACER: NoopTracer | InMemoryTracer | None = None


def get_tracer() -> NoopTracer | InMemoryTracer:
    """进程级 tracer 单例（CDP_TRACING 缺省 noop；"local" 本地捕获器）。"""
    global _TRACER
    if _TRACER is None:
        from app.config import get_settings

        mode = (get_settings().tracing_mode or "noop").strip().lower()
        _TRACER = InMemoryTracer() if mode == "local" else NoopTracer()
    return _TRACER


def tracing_status() -> dict:
    """tracing 状态摘要（/api/metrics 附带，noop 明示）。"""
    t = get_tracer()
    summary = t.export_summary()
    if isinstance(t, InMemoryTracer):
        summary.pop("tree", None)
        summary.pop("children_counts", None)
        summary.pop("names", None)
    return summary


def reset_tracer_for_tests(mode: str | None = None) -> None:
    """测试注入：按 mode 重建 tracer（noop/local）。"""
    global _TRACER
    _TRACER = InMemoryTracer() if (mode or "noop") == "local" else NoopTracer()
