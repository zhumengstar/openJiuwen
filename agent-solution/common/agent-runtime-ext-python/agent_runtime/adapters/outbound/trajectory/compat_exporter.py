# coding: utf-8

"""CompatSpanExporter：OTel 属性兼容层（SpanExporter 包装）。

version-scope DFX-001 的结构化属性格式要求：时间字段统一 **ISO 8601 带时区**。

引擎 `OtelAgentHandler` 的时间属性是 `str(naive datetime)`——空格分隔、
**无时区**（`openjiuwen/extensions/tracer_otel/handler.py:182,206` 的
`OJ_START_TIME` / `OJ_END_TIME`）。本层在导出前把这两个属性重写为
ISO 8601 带时区；重写不出来（形态意外）时**移除**该两属性——
top-level 的 `start_time` / `end_time` 已是单源真相，留一个非规范副本
比没有更糟（与 Java 批一 `OtelCompatSpanExporter` 同一取舍）。

## 落点为什么是 exporter 包装层

时间属性在 span 结束（on_end）前才写入，SpanProcessor.on_start 时不可得、
on_end 只读——统一落 exporter 包装层（与 Java 批一同一个判定的结论）。
"""
from __future__ import annotations

from datetime import datetime
from typing import Sequence

from opentelemetry.sdk.trace import ReadableSpan
from opentelemetry.sdk.trace.export import SpanExporter, SpanExportResult

_TIME_ATTRS = ("openjiuwen.start_time", "openjiuwen.end_time")


def _to_iso_z(raw: object) -> str:
    """把 `str(naive datetime)`（空格分隔无时区）重写为 ISO 8601 带时区。

    引擎时间由 `datetime.now(tz=tzlocal()).replace(tzinfo=None)` 产生——
    语义上是**本地时间丢了时区**，故按本地时区还原，统一输出 `+08:00` 形态
    （用 `astimezone()` 的本机偏移）。解析失败返回空串（调用方移除属性）。
    """
    if not isinstance(raw, str) or not raw.strip():
        return ""
    text = raw.strip()
    try:
        parsed = datetime.fromisoformat(text)
    except ValueError:
        return ""
    if parsed.tzinfo is None:
        parsed = parsed.astimezone()  # 引擎值是本地时间，按本机时区还原
    return parsed.isoformat()


class CompatSpanExporter(SpanExporter):
    """包装下游 OTLP exporter：导出前重写/移除时间属性。

    **不可变约束**：`Span.end()` 会把属性快照置为不可变（`sdk/trace/__init__.py` 的 `Span.end`
    （`self._attributes._immutable = True`））——export 时拿到的是只读副本，
    改时间属性只能**重建 span**，不能原地改。
    """

    def __init__(self, delegate: SpanExporter) -> None:
        self._delegate = delegate

    def export(self, spans: Sequence[ReadableSpan]) -> SpanExportResult:
        return self._delegate.export([self._rewrite(span) for span in spans])

    def shutdown(self) -> None:
        self._delegate.shutdown()

    def force_flush(self, timeout_millis: int = 30000) -> bool:
        return self._delegate.force_flush(timeout_millis)

    @staticmethod
    def _rewrite(span: ReadableSpan) -> ReadableSpan:
        attrs = span.attributes
        if not attrs or not any(key in attrs for key in _TIME_ATTRS):
            return span
        new_attrs = dict(attrs)
        for key in _TIME_ATTRS:
            if key not in new_attrs:
                continue
            rewritten = _to_iso_z(new_attrs[key])
            if rewritten:
                new_attrs[key] = rewritten
            else:
                del new_attrs[key]
        return ReadableSpan(
            name=span.name,
            context=span.context,
            parent=span.parent,
            resource=span.resource,
            attributes=new_attrs,
            events=span.events,
            links=span.links,
            kind=span.kind,
            instrumentation_info=span.instrumentation_info,
            status=span.status,
            start_time=span.start_time,
            end_time=span.end_time,
            instrumentation_scope=span.instrumentation_scope,
        )
