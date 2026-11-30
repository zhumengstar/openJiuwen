# coding: utf-8
"""目标 TLS 材料解析与同步装配校验（Feat-Func-043b §4.2/§6.3②）。

``resolve_tls_material`` 完成详设 §4.2.1 的配置层检查（步 1 至 7 里不依赖库文件的
步 1 至 6）：先在同步装配阶段由 ``validate_endpoints`` 调用，之后启动初始化钩子里
``register_target`` 再调用一次取得材料——纯函数，两次结果相同。读库文件（步 8）
在 ``ssl_context.build_ssl_context``，不在此处。

**依赖纪律**：本模块在出站适配层（安全目录），只依赖标准库与端口层（``TlsSettings``
等数据类与 ``SecretValue``）——适配层不得反向依赖装配层（依赖方向门禁），因此 E01 至
E05 与 E22/E23 的本体异常自持在本模块（``TlsConfigError``，继承 ``ValueError``，与
``SessionHeaderModeConfigError``/``SkillHubConfigError`` 同一先例），由装配函数
翻译成装配层的 ``ConfigError``（``raise ... from``，因果不断）。

错误带目标标识与失败代码，不含口令（详设 §4.2.1）。
"""

from __future__ import annotations

from dataclasses import dataclass
from typing import Any, Optional, Sequence

from agent_runtime.ports.outbound_security import GlobalTlsSettings, TlsSettings
from agent_runtime.ports.secret import SecretValue

__all__ = [
    "TlsConfigError",
    "TlsMaterial",
    "resolve_tls_material",
    "validate_endpoints",
]

#: 两级皆空时的缺省协议范围（详设 §4.2.1 步 3 合并规则）。
_DEFAULT_PROTOCOLS: tuple[str, ...] = ("TLSv1.2", "TLSv1.3")
_ALLOWED_PROTOCOLS: frozenset[str] = frozenset(_DEFAULT_PROTOCOLS)
_ALLOWED_STORE_TYPES: frozenset[str] = frozenset({"PKCS12", "PEM"})


class TlsConfigError(ValueError):
    """目标 TLS 配置层检查失败（E01 至 E05、E22、E23 的本体异常）。

    错误消息带目标标识（端点 ``agent_id``）与失败代码（``kind/code``），不含口令。
    装配函数把它翻译成装配层 ``ConfigError``（§6.3②：同步装配阶段的错误在构建应用
    时同步抛出，不受 ``init_fail_fast`` 影响）。
    """

    def __init__(self, target_id: str, code: str, text: str) -> None:
        self.target_id = target_id
        self.code = code
        super().__init__(f"endpoint {target_id}: {code}: {text}")


@dataclass(frozen=True)
class TlsMaterial:
    """合并后的目标 TLS 材料（详设 §2.3.1）；不含库文件内容。

    字段可空性（详设 §2.3.1 字段可空性行）：没配的库，位置为空串、口令为
    ``SecretValue.of("")``、类型为空串规范化（空按 ``PKCS12``）；
    ``enabled_protocols`` 恒非空。
    """

    key_store_location: str
    key_store_password: SecretValue
    key_store_type: str
    trust_store_location: str
    trust_store_password: SecretValue
    trust_store_type: str
    enabled_protocols: tuple[str, ...]
    verify_hostname: bool


def _is_blank(value: object) -> bool:
    """仅含空白（或未配置）视同空（详设 §4.2.1，与上游 ``firstNonBlank`` 一致）。"""
    return not value or not str(value).strip()


def _blankable(value: str) -> str:
    """空白判定通过的值原样返回，不展开、不做前缀语义（§4.2.1）。"""
    return value


def _first_non_blank(inline: object, global_value: object) -> str:
    """「内联非空白否则全局」合并（§4.2.1 步 3，与上游 ``firstNonBlank`` 一致）。"""
    if not _is_blank(inline):
        return str(inline)
    return str(global_value) if global_value is not None else ""


def _resolve_protocols(inline: tuple[str, ...], global_protocols: Optional[tuple[str, ...]]) -> tuple[str, ...]:
    """协议「内联非空，否则全局非空，否则缺省」（§4.2.1 步 3；``ref=inline`` 时
    传 ``None`` 表示完全不读全局，此时只走内联与缺省两级）。"""
    if inline:
        return tuple(inline)
    if global_protocols is not None and global_protocols:
        return tuple(global_protocols)
    return _DEFAULT_PROTOCOLS


def _normalize_store_type(target_id: str, raw: object, field: str) -> str:
    """库类型规范化（§4.2.1 步 5）：空或仅空白按 ``PKCS12``，大小写不敏感，
    规范化为大写；其余 → E05。"""
    text = str(raw or "")
    if _is_blank(text):
        return "PKCS12"
    normalized = text.strip().upper()
    if normalized not in _ALLOWED_STORE_TYPES:
        raise TlsConfigError(
            target_id,
            "tls_config/store_type_unsupported",
            f"{field}：库类型 {text} 不支持，可用 PKCS12 或 PEM",
        )
    return normalized


def _check_protocols(target_id: str, protocols: tuple[str, ...]) -> None:
    """协议名须全部为精确的 ``TLSv1.2`` 或 ``TLSv1.3``（§4.2.1 步 4，E04）。"""
    for protocol in protocols:
        if protocol not in _ALLOWED_PROTOCOLS:
            raise TlsConfigError(
                target_id,
                "tls_config/protocol_invalid",
                f"enabled_protocols：协议名 {protocol!r} 不是 TLSv1.2 或 TLSv1.3",
            )


def resolve_tls_material(
    target_id: str,
    tls: Optional[TlsSettings],
    global_tls: GlobalTlsSettings,
) -> Optional[TlsMaterial]:
    """合并端点 ``tls`` 段与全局 ``security.tls``，完成配置层检查（§4.2.1 步 1 至 6）。

    - 步 1：``tls`` 为空或 ``enabled=False`` → 返回 ``None``（整段不检查，其中的
      非法值不报错）。
    - 步 2：``ref`` 去首尾空白、转小写后须为 ``inline`` 或 ``global``，否则
      ``tls_config/ref_invalid``（E01）。
    - 步 3：``ref=global`` 时全局 ``security.tls.enabled`` 须为真（否则
      ``tls_config/global_disabled``，E02）；六个库字段与协议按「内联非空白否则
      全局」合并。**``ref=inline`` 完全不读全局**：库字段只取内联，协议取内联
      非空否则缺省。
    - 步 4：协议名须全部为精确的 ``TLSv1.2`` / ``TLSv1.3``，否则
      ``tls_config/protocol_invalid``（E04）。
    - 步 5：库类型（空或仅空白即 ``PKCS12``，大小写不敏感，规范化为大写）须为
      ``PKCS12`` 或 ``PEM``，否则 ``tls_config/store_type_unsupported``（E05）。
    - 步 6：合并后须至少有信任库或客户端证书库之一，否则 ``tls_config/no_store``
      （E03）。

    **此函数不读文件**——库文件读取在 ``ssl_context.build_ssl_context``（步 8）。
    ``verify_hostname`` 恒取内联值（全局段没有这个字段）。
    """
    if tls is None or not tls.enabled:
        return None

    ref = str(tls.ref or "").strip().lower()
    if ref not in ("inline", "global"):
        raise TlsConfigError(
            target_id,
            "tls_config/ref_invalid",
            f"tls.ref：{tls.ref!r} 去首尾空白转小写后不是 inline 或 global",
        )

    if ref == "global":
        if not global_tls.enabled:
            raise TlsConfigError(
                target_id,
                "tls_config/global_disabled",
                "tls.ref=global 要求 security.tls.enabled=true",
            )
        key_store_location = _first_non_blank(tls.key_store, global_tls.key_store)
        if _is_blank(tls.key_store_password.reveal()):
            key_store_password = global_tls.key_store_password
        else:
            key_store_password = tls.key_store_password
        key_store_type_raw = _first_non_blank(tls.key_store_type, global_tls.key_store_type)
        trust_store_location = _first_non_blank(tls.trust_store, global_tls.trust_store)
        if _is_blank(tls.trust_store_password.reveal()):
            trust_store_password = global_tls.trust_store_password
        else:
            trust_store_password = tls.trust_store_password
        trust_store_type_raw = _first_non_blank(tls.trust_store_type, global_tls.trust_store_type)
        protocols = _resolve_protocols(tls.enabled_protocols, global_tls.enabled_protocols)
    else:
        # ``ref=inline`` 完全不读全局：库字段只取内联，协议取内联非空否则缺省。
        key_store_location = _blankable(str(tls.key_store or ""))
        key_store_password = tls.key_store_password
        key_store_type_raw = str(tls.key_store_type or "")
        trust_store_location = _blankable(str(tls.trust_store or ""))
        trust_store_password = tls.trust_store_password
        trust_store_type_raw = str(tls.trust_store_type or "")
        protocols = _resolve_protocols(tls.enabled_protocols, None)

    _check_protocols(target_id, protocols)
    key_store_type = _normalize_store_type(target_id, key_store_type_raw, "key_store_type")
    trust_store_type = _normalize_store_type(target_id, trust_store_type_raw, "trust_store_type")

    if _is_blank(key_store_location) and _is_blank(trust_store_location):
        raise TlsConfigError(
            target_id,
            "tls_config/no_store",
            "tls.enabled=true 要求至少配置 key-store 或 trust-store",
        )

    return TlsMaterial(
        key_store_location=key_store_location,
        key_store_password=key_store_password,
        key_store_type=key_store_type,
        trust_store_location=trust_store_location,
        trust_store_password=trust_store_password,
        trust_store_type=trust_store_type,
        enabled_protocols=protocols,
        verify_hostname=tls.verify_hostname,
    )


def validate_endpoints(security: Optional[Any], endpoints: Sequence[Any]) -> None:
    """同步装配阶段的配置检查（§6.3②、§4.3.1 分支⑤），纯配置检查：不读文件、
    不联网、不建任何客户端、不调认证扩展。

    ``endpoints`` 的元素读 ``agent_id``、``url``、``tls`` 三个属性（配置层端点与
    适配层端点都满足）。次序固定：

    ① 有端点 ``tls.enabled=true`` 而 ``security`` 为 ``None`` →
      ``tls_config/security_missing``（E22）——不静默按未配置处理；
    ② ``security`` 不为 ``None`` 时，对每个被接管（``involves``）的端点调
      ``resolve_tls_material``（E01 至 E05，纯函数）；不检查发现基址的协议
      （发现基址可为 ``http``，与上游一致；E24 只在启动初始化钩子里查 Card
      选出的调用地址）；
    ③ 被接管端点与其他端点（无论是否被接管）发现基址重复 →
      ``tls_config/duplicate_url``（E23，现行以发现基址为键存放底层客户端，
      重复会相互覆盖）。

    失败抛 ``TlsConfigError``（本体异常）；装配函数翻译成装配层 ``ConfigError``。
    """
    endpoint_list = list(endpoints)

    if security is None:
        for endpoint in endpoint_list:
            tls = getattr(endpoint, "tls", None)
            if tls is not None and getattr(tls, "enabled", False):
                raise TlsConfigError(
                    str(getattr(endpoint, "agent_id", "")),
                    "tls_config/security_missing",
                    "端点启用目标 TLS（tls.enabled=true）而装配未传 security 对象",
                )
        return

    involved = [e for e in endpoint_list if security.involves(getattr(e, "tls", None))]

    for endpoint in involved:
        resolve_tls_material(
            str(getattr(endpoint, "agent_id", "")),
            getattr(endpoint, "tls", None),
            security.global_tls,
        )

    for endpoint in involved:
        url = str(getattr(endpoint, "url", ""))
        # 按出现次数判重而不是按对象同一性：``[ep, ep]`` 同对象两次也要报
        # （对象同一性跳过会漏报）。
        duplicates = sum(1 for other in endpoint_list if str(getattr(other, "url", "")) == url)
        if duplicates > 1:
            raise TlsConfigError(
                str(getattr(endpoint, "agent_id", "")),
                "tls_config/duplicate_url",
                f"被接管端点与其他端点发现基址重复：{url}",
            )
