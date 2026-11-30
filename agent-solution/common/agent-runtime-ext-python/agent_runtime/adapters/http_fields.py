"""HTTP 头名与头值的合法性判定（RFC 9110 §5.1 token、§5.5 field-value）。

外部提供的字符串（认证扩展返回的头、推送配置里的令牌与凭据）拼进请求头之前用它判：
不合法的值到发送期才会被 h11 以 `Illegal header value b'<完整值>'` 拒绝，而那条异常文案
带着完整头值，经日志打印就把凭据原文写进了运行日志（Feat-Func-043b §2.3.1、§9.1、C13）。
"""

from __future__ import annotations

import re

#: 头名：RFC 9110 token。
_TOKEN = re.compile(r"[!#$%&'*+\-.^_`|~0-9A-Za-z]+")
#: 头值里不允许的字符：除水平制表外的控制字符、删除符，以及**非 ASCII**（可见 ASCII、空格、制表放行）。
#: RFC 9110 的 field-value 允许 obs-text，但本仓的 HTTP 客户端 httpx 对字符串头按 ASCII 编码，非 ASCII 在
#: 发送期抛 `UnicodeEncodeError`，消息带出凭据字符与位置——不走 `auth_failed/header_invalid` 而成了泄漏面
#: （!881 检视 C6）。上游 Java 不预校验、交 JDK；这里按本仓的客户端取舍。
_FORBIDDEN_IN_VALUE = re.compile(r"[\x00-\x08\x0a-\x1f\x7f-\U0010ffff]")


def is_valid_header_name(name: str) -> bool:
    """头名是否为合法 token。"""
    return bool(_TOKEN.fullmatch(name))


def is_valid_header_value(value: str) -> bool:
    """头值是否合法：只含可见 ASCII、空格与制表，首尾无空白（h11 同样拒首尾空白）。"""
    if _FORBIDDEN_IN_VALUE.search(value):
        return False
    return value == value.strip(" \t")
