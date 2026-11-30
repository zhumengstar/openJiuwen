# coding: utf-8

"""基座自身的异常类型（Feat-Func-000b §3.1）。

单独成文件，使调用方**只为拿异常类型而导入时不牵连实现模块**——
异常类型出现在调用方的 except 子句里，那是最不该引发额外导入的位置。

装配的两类失败**类型可区分**是刻意的：调用方据类型就能知道是「没装这个适配件」
还是「装了但坏了」，那是两种完全不同的处置——前者去装包，后者去查适配件本身。
"""
from __future__ import annotations


class ExtensionNotFound(LookupError):
    """选不出实现：按名未匹配，或该扩展点下零条目。"""


class ExtensionLoadError(RuntimeError):
    """条目找到了但装不上：导入或实例化失败。"""


class ConfigError(ValueError):
    """配置加载或校验失败。**消息中必含字段路径**。

    配置错误发生在启动期，而启动期的错误信息是运维唯一的线索。一条
    「值不是整数」与一条「`redis.pool.max_connections` 的值 'abc' 不是整数」
    之间的差距，是十分钟与一整天。
    """
