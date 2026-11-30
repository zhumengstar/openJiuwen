# -*- coding: utf-8 -*-
"""工具逻辑名 → 宿主 provider 解析（L3 解耦）。

SKILL.md 只声明**逻辑工具名**（``requires.tools``），不 import 任何宿主实现符号；
宿主在装配期把具体工具对象注册进本目录，Skill 包因此可以跨项目复用——
外部项目只要注册同名 provider，同一份 SKILL.md 即可在其宿主上执行。

本项目内置 14 个工具由 ``agent/tools.py`` 在导入时注册；外部项目可调用
``register_tool_provider`` 覆盖或追加。未解析的逻辑名在校验期报错（fail-closed），
不会静默降级为"技能存在但永远无法执行"。
"""
from __future__ import annotations

from typing import Any, Callable

_PROVIDERS: dict[str, Callable[[], Any]] = {}


def register_tool_provider(logical_name: str, provider: Callable[[], Any]) -> None:
    """注册逻辑工具名的解析器（provider 返回工具对象；同名覆盖）。"""
    if not logical_name:
        raise ValueError("逻辑工具名不能为空")
    if not callable(provider):
        raise TypeError(f"provider 必须可调用：{logical_name}")
    _PROVIDERS[logical_name] = provider


def unregister_tool_provider(logical_name: str) -> None:
    _PROVIDERS.pop(logical_name, None)


def provider_names() -> set[str]:
    return set(_PROVIDERS)


def resolve(logical_name: str) -> Any:
    """解析逻辑工具名；未注册时抛 KeyError（显式失败，不含糊回退）。"""
    try:
        provider = _PROVIDERS[logical_name]
    except KeyError:
        raise KeyError(
            f"逻辑工具 {logical_name} 未被宿主解析：请在宿主 register_tool_provider"
            f"（已注册：{sorted(_PROVIDERS)}）"
        ) from None
    return provider()
