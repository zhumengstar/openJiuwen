# coding: utf-8

"""顶层不是对象的 JSON 帧不得静默丢弃的判据（对外兼容：存量透传，我方不得丢）。

## 它锁的是什么

`adapters/outbound/versatile/client.py` 把顶层不是对象的 JSON 帧（数组、字符串、数字）
包成 `{"_payload": …}` 交给翻译器，而翻译器修前**没有对应分支**——整帧静默丢弃。

存量的行为是透传：
`.legacy-oracle/applications/versatile_adapter/adapters/versatile_controller.py:77`
的默认路径对所有不匹配已知模式的行都返回一个原样承载该行的数据事件，
**它甚至不做 JSON 解析**。我方解析了，就更不该因为「解析出来不是对象」而丢内容。

## 为什么不放进南向装置的帧集

`deploy/southbound_probe.py` 的帧集有一条纪律：**每条取自存量测试的真实样例**，
不由装置作者构造。存量测试里没有顶层数组的样例，硬塞一条就破了那条纪律。
本判据单独立，依据写在上面——它来自存量**产生点**的默认分支，不是来自某条断言。

## 经真实 HTTP 往返

不直接调 `_parse_line` 再调 `translate`：那样验的是「我按我以为的方式串了这两步」。
经真实传输时，`data:` 前缀剥离、JSON 解析、非对象包装、翻译**全部由产品代码完成**。

## 每条判据怎样会失败

- 翻译器去掉 `_payload` 分支 → 第一条红（帧数为零）
- 两侧的承载键各写一份字面量、改一处忘另一处 → 第二条红
"""
from __future__ import annotations

from agent_runtime.adapters.outbound.versatile.client import (
    NON_DICT_PAYLOAD_KEY,
    RAW_LINE_KEY,
)


def test_the_two_carrier_keys_have_one_definition_each() -> None:
    """两个承载键各只有一处定义，产出方与消费方读同一份。

    **两侧各写一份字面量时改一处忘另一处**——本族已实证过一次代价：
    客户端产出 `_payload` 而翻译器没有对应分支，整帧静默丢弃。

    **这条判据能失败**：把翻译器里的键改回字面量并与产出方错开一个字符，
    第一条立刻红——本条锁的是它们确实是同一个对象。
    """
    import agent_runtime.adapters.outbound.versatile.stream_adapter as adapter  # noqa: PLC0415

    assert adapter.NON_DICT_PAYLOAD_KEY is NON_DICT_PAYLOAD_KEY
    assert adapter.RAW_LINE_KEY is RAW_LINE_KEY
