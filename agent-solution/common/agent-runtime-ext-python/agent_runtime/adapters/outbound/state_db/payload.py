# coding: utf-8

"""载荷归一化：把数据库读回来的任意形态收敛成业务字典。

## 为什么需要归一化

同一列在不同后端与不同历史版本下读回来的类型不一样：字典、JSON 文本、
字节串，还有空值。消费方要的始终是一个字典。**归一化的每一条分支都对齐存量**——
它决定了读回来的形态，是对外可观察行为。

## 为什么在适配层而不在领域层

根设计把领域层定为**封闭清单**——三个权威数据对象加任务状态机，
例外须逐条具名批准。载荷归一化是**数据库行到记录的翻译规则**，
不是领域对象，故随它的唯一消费方落在出站适配里。

## 兜底一律包成 `{"value": ...}`

不可解析的内容不丢弃、也不抛错，包一层交给消费方。丢弃会让数据静默消失，
抛错会让一条坏记录拖垮整个读路径。
"""
from __future__ import annotations

import json
from typing import Any


def normalize_payload(payload: Any) -> dict[str, Any]:
    """把任意载荷收敛成字典。分支顺序与存量一致，顺序变了行为就变了。"""
    if isinstance(payload, dict):
        return payload
    if isinstance(payload, (bytes, bytearray)):
        try:
            payload = payload.decode("utf-8")
        except Exception:
            return {"value": str(payload)}
    if isinstance(payload, str):
        text = payload.strip()
        if not text:
            return {}
        try:
            loaded = json.loads(text)
        except Exception:
            return {"value": payload}
        return loaded if isinstance(loaded, dict) else {"value": loaded}
    if payload is None:
        return {}
    return {"value": payload}
