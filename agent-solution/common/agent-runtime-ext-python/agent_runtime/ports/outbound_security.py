# coding: utf-8

"""TLS 配置、安全准备失败异常与失败注记（Feat-Func-043b 详设 §2.3.1 端口层）。

本模块只依赖标准库（与 ``SecretValue`` 同为端口层依赖纪律：内层不得引入框架与
第三方包）。读 ``PKCS12`` / ``PEM`` 的库（``cryptography`` 与 ``ssl``）都在适配层，
按配置在装配期惰性导入（详设 §4.3.3）。
"""

from __future__ import annotations

from dataclasses import dataclass
from typing import Protocol

from agent_runtime.ports.secret import SecretValue

__all__ = [
    "CredentialDecryptor",
    "GlobalTlsSettings",
    "OutboundSecurityError",
    "TlsSettings",
    "note_tls_failure",
    "outbound_security_reason_text",
    "safe_message",
    "tls_failure_note",
]


@dataclass(frozen=True)
class TlsSettings:
    """端点的 ``tls`` 子段；配置层直接绑定（详设 §6.1/§6.3）。

    库类型留空表示按 ``PKCS12`` 处理（判断 10：只有这两种类型）。``ref`` 为
    ``global`` 时本段只带口令与协议，库路径取全局（合并规则见详设 §4.3.1 的
    装配期函数，不在这里）。
    """

    enabled: bool = False
    ref: str = "inline"
    key_store: str = ""
    key_store_password: SecretValue = SecretValue.of("")
    key_store_type: str = ""
    trust_store: str = ""
    trust_store_password: SecretValue = SecretValue.of("")
    trust_store_type: str = ""
    enabled_protocols: tuple[str, ...] = ()
    verify_hostname: bool = True


@dataclass(frozen=True)
class GlobalTlsSettings:
    """``security.tls`` 全局段；端点 ``ref: global`` 时从这里继承库与库类型。"""

    enabled: bool = False
    key_store: str = ""
    key_store_password: SecretValue = SecretValue.of("")
    key_store_type: str = "PKCS12"
    trust_store: str = ""
    trust_store_password: SecretValue = SecretValue.of("")
    trust_store_type: str = "PKCS12"
    enabled_protocols: tuple[str, ...] = ("TLSv1.2", "TLSv1.3")


class CredentialDecryptor(Protocol):
    """凭据解密器契约（与既有 ``PassthroughDecryptor.decrypt`` 同形）。

    场景参数是调用方自报的用途（如 ``tls_truststore_password``），宿主实现据此
    选密钥；不区分场景的实现忽略它即可。
    """

    def decrypt(self, ciphertext: str, *, scene: str = "") -> str:
        ...


#: 首用失败家族的固定原因句（详设 §9.12/§4.6.1：五原因、目标标识与原异常原文
#: 只进展示、不进失败归类匹配——T37「目标标识含 protocol 时也不归为协议错误」、
#: T87「原因为 429 的扩展异常不归限流」）。
_FIRST_USE_KINDS = frozenset({"auth_failed", "auth_unsupported", "client_build"})

_FIRST_USE_REASONS: dict[str, str] = {
    "auth_failed/extension_error": "认证扩展失败",
    "auth_unsupported/query_params": "认证参数不受支持",
    "auth_failed/header_invalid": "认证头不合法",
    "client_build/create_failed": "客户端创建失败",
    "client_build/address_mismatch": "客户端创建失败",
    "client_build/closed": "客户端已关闭",
}

#: 未知首用 code 的兜底原因句按 kind 取（详设五原因之外的 code 不进归类匹配串）。
_FIRST_USE_REASONS_BY_KIND: dict[str, str] = {
    "auth_failed": "认证扩展失败",
    "auth_unsupported": "认证参数不受支持",
    "client_build": "客户端创建失败",
}


def safe_message(cause: BaseException) -> str:
    """原异常原文；原文为空白时取类的简单名。

    照上游 ``RemoteInvocationBatchMapper.safeMessage``：消息为 ``null``/空白取类名，
    否则原样（非空原文不去首尾空白）。
    """
    # 上游读 ``getMessage()``。Python 的对应取法**按参数形状分**：
    # 只有一个字符串参数时它就是消息（``ValueError("x")``、``KeyError("  boom  ")``，
    # 原文逐字、不加工）；参数不止一个时消息得由各参数拼出，取 ``str(cause)``——
    # 标准库 ``urllib.error.HTTPError(url, code, msg, hdrs, fp)`` 属这一类，它的
    # args[0] 是 **URL**，只读 args[0] 会把「HTTP Error 429: Too Many Requests」读成
    # 一条地址，于是 429 被错归成不可用、失败原因也丢了。沿革见台账 NAR-0698。
    if len(cause.args) == 1 and isinstance(cause.args[0], str):
        message = cause.args[0]
    else:
        message = str(cause)
    return message if message.strip() else type(cause).__name__


class OutboundSecurityError(Exception):
    """安全准备失败的统一异常（详设 §8）。

    ``str()`` 即对外文案：首用失败家族（``auth_failed``/``auth_unsupported``/
    ``client_build``）是固定句式「出站安全准备失败：<原因>，目标 <id>」，有原异常
    （``__cause__``）时句尾追加「：<原异常原文>」（``safe_message``：原文空白取类名）；
    启动期家族（``tls_config``/``tls_material``/``no_interface``）返回构造参数
    ``message`` 原样（可含目标标识与库位置，不含口令）。机器分支用 ``kind``/``code``
    属性，不解析文案；失败归类读原异常（``__cause__``）的原文（``safe_message``），无原异常时用
    ``outbound_security_reason_text``（原因句）；两者都不解析 ``str()``（详设 §4.6.1）。
    沿革见台账 NAR-0699。
    """

    def __init__(self, kind: str, code: str, target_id: str, message: str) -> None:
        super().__init__(message)
        self.kind = kind
        self.code = code
        self.target_id = target_id

    def __str__(self) -> str:
        if self.kind in _FIRST_USE_KINDS:
            reason = _FIRST_USE_REASONS.get(self.code, _FIRST_USE_REASONS_BY_KIND[self.kind])
            text = f"出站安全准备失败：{reason}，目标 {self.target_id}"
            cause = self.__cause__
            if cause is not None and cause is not self:
                text = f"{text}：{safe_message(cause)}"
            return text
        return super().__str__()


def outbound_security_reason_text(exc: BaseException) -> "str | None":
    """``OutboundSecurityError`` 的失败归类匹配文本：只取固定原因句。

    目标标识与原异常原文都不进匹配（T37/T87；与上游的显式差异登记详设 §13）；
    原异常原文只进展示文案（T42）。非 ``OutboundSecurityError`` 或启动期家族返回
    ``None``（归类走现行路径）。
    """
    if not isinstance(exc, OutboundSecurityError):
        return None
    if exc.kind not in _FIRST_USE_KINDS:
        return None
    reason = _FIRST_USE_REASONS.get(exc.code, _FIRST_USE_REASONS_BY_KIND[exc.kind])
    return f"出站安全准备失败：{reason}"


#: TLS 失败注记属性名。注记只加这一个属性，不改异常的
#: 类型、cause、context 与重发判定读取的任何东西（T63）。
_TLS_FAILURE_NOTE_ATTR = "_outbound_tls_failure_note"


def note_tls_failure(exc: BaseException, *, recognized: bool) -> None:
    """在异常对象上记 TLS 失败注记。

    ``recognized=True``：已识别为握手阶段 TLS 失败；``False``：未识别（只提示）。
    无注记的异常读回 ``None``。
    """
    setattr(exc, _TLS_FAILURE_NOTE_ATTR, recognized)


def tls_failure_note(exc: BaseException) -> "bool | None":
    """读 TLS 失败注记：``None`` = 无注记；``True``/``False`` = 已识别/未识别。"""
    note = getattr(exc, _TLS_FAILURE_NOTE_ATTR, None)
    return note if isinstance(note, bool) else None
