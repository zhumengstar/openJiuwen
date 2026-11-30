# coding: utf-8

"""OtelJsonAgentHandler：chain/tool 正文预序列化为合法 JSON（DFX-001 契约硬条款）。

## 它修什么

引擎 `OtelAgentHandler` 对 chain/tool 的 `agent.inputs` / `agent.outputs` 直接
调 `redact(inputs)`，而 `redact()` 对 dict 走 `str(value)`——产出**单引号
Python repr**（`openjiuwen/extensions/tracer_otel/redaction.py` 的 `redact`），
不是合法 JSON。version-scope DFX-001 要求以字符串承载的结构化属性必须是
合法 JSON（双引号、可直接解析），禁止任何语言对象 repr / toString 形态。

## 为什么子类化可行

本类覆写 chain/plugin 四个事件方法，**先把 inputs/outputs 用 `json.dumps`
序列化为字符串再调 super**——父类 `redact()` 对 str 输入是恒等透传
（redaction 关闭且 `max_attr_length <= 0` 时，`redaction.py` 对 str 原样返回），
落盘即合法 JSON。

llm 路径（`gen_ai.prompt/completion`）引擎已 json.dumps（`handler.py` 的 `_serialize`），不在本类处理范围。

**配套装配要求**：`OtelTracerConfig` 须 `redaction_enabled=False` 且
`max_attr_length <= 0`——截断追加的省略号会破坏 JSON 合法性。
"""
from __future__ import annotations

import json
from typing import Any

from openjiuwen.extensions.tracer_otel.handler import OtelAgentHandler


def _to_json(value: Any) -> Any:
    """把任意值转为合法 JSON 字符串；无法序列化时退为 str（保底不失真）。

    已是 str 的原样返回（父类 redact 对 str 恒等透传，重复序列化会产生
    双重引号——把 `"{"a":1}"` 变成 `""{\\"a\\":1}""`）。
    """
    if isinstance(value, str):
        return value
    try:
        return json.dumps(value, ensure_ascii=False, default=str)
    except (TypeError, ValueError):
        return str(value)


class OtelJsonAgentHandler(OtelAgentHandler):
    """chain/tool 正文 JSON 化的 handler 子类（注册进 TracerHandlerRegistry 用）。"""

    async def on_chain_start(self, span, inputs: Any, instance_info: dict, **kwargs):
        await super().on_chain_start(span, _to_json(inputs), instance_info, **kwargs)

    async def on_chain_end(self, span, outputs: Any, **kwargs):
        await super().on_chain_end(span, _to_json(outputs), **kwargs)

    async def on_plugin_start(self, span, inputs: Any, instance_info: dict, **kwargs):
        await super().on_plugin_start(span, _to_json(inputs), instance_info, **kwargs)

    async def on_plugin_end(self, span, outputs: Any, **kwargs):
        await super().on_plugin_end(span, _to_json(outputs), **kwargs)
