# coding: utf-8

"""按运行时配置选取扩展点实现与凭据解密器。

## 它补的那一段

`runtime.extensions.*` 与 `runtime.credential.*` 两段配置由本模块接到选取逻辑：
`ExtensionRegistry.resolve(point, name=...)` 按名选取扩展点实现、`resolve_decryptor(name)`
按名解析解密器。不接时宿主在配置里写 `extensions.<点>.impl: 某实现` 或
`credential.decryptor: 某解密器`，装配照旧按优先级选第一个、解密器照旧是内建透传，
配置看起来生效了，实际没有。

## 「指定但未发现即失败」不许回退

两段的文档串各自写明了这条语义。静默回落的后果不对称：

- 扩展点回落 → 跑的是另一个实现，行为差异要到运行期才暴露
- 解密器回落到透传 → **宿主以为密文已解密，而实际把密文原样传给了下游连接**，
  表现为认证失败，排查时不会有人想到解密器压根没装上

所以这里一律抛出，让它在**装配期**失败。沿革见台账 NAR-0582。
"""
from __future__ import annotations

import logging
from typing import Any, Optional

from agent_runtime.bootstrap.config.loader import resolve_decryptor

_logger = logging.getLogger(__name__)


def resolve_extension(
    config: Any,
    extension_point: str,
    *,
    registry: Optional[Any] = None,
) -> Optional[object]:
    """按 `runtime.extensions.<扩展点>.impl` 选取实现；未配置返回空。

    **未配置返回空而不是「按优先级选第一个」**：由调用方决定没配时用什么——
    有的扩展点有内建默认，有的干脆不装。在这里替调用方选，会让「没配」
    与「配了正好选中同一个」在读数上分不开。

    指定了名字却发现不到时抛出，不回退。
    """
    section = getattr(getattr(config, "extensions", None) or {}, "get", lambda *_: None)(
        extension_point
    )
    impl = getattr(section, "impl", "") if section is not None else ""
    if not impl:
        return None

    if registry is None:
        # 惰性导入：注册表会拉进扩展点发现的整条链。放模块顶层时，
        # 一个没配任何扩展点的部署也要付这份导入代价，并违反宿主「未启用即不导入实现件」
        # 的约束。沿革见台账 NAR-0583。
        from agent_runtime.bootstrap.registry import ExtensionRegistry  # noqa: PLC0415

        registry = ExtensionRegistry()
    resolved = registry.resolve(extension_point, name=impl)
    _logger.info("扩展点 %s 按配置选取实现：%s", extension_point, impl)
    return resolved


def resolve_credential_decryptor(config: Any) -> Any:
    """按 `runtime.credential.decryptor` 解析解密器；未配置用内建透传。

    留空与指定失败是两种情形，不可合并处置：前者是宿主明确表示「配置里没有密文」，
    后者是宿主装了但装错了——后者必须在装配期抛出。
    """
    name = getattr(getattr(config, "credential", None), "decryptor", "") or ""
    decryptor = resolve_decryptor(name)
    if name:
        _logger.info("凭据解密器按配置选取：%s", name)
    return decryptor


__all__ = ["resolve_credential_decryptor", "resolve_extension"]
