# coding: utf-8
"""实际调用地址选择（Feat-Func-043b §4.4）。

在 Card 的接口里取第一个协议绑定属于 JSONRPC 的接口所属协议、再按版本档次
选接口：恰为 1.0（字符串相等，``"1.0.0"`` 不算）→ 大于 1.0 → 不小于 0.3 →
无版本号；版本串非法的接口被忽略（只剩这类接口时无兼容接口）。规则读自
协议库的私有静态方法（a2a 1.0.0 ``ClientFactory._find_best_interface``），
本篇自行实现、不调用该方法（T34 钉住与协议库逐字一致）。

返回选出的地址（字符串）；没有兼容接口返回 ``None``。地址的空串/非绝对
``http``/``https`` 检查与带目标 TLS 目标的 ``https`` 检查在调用方
（``SecuredA2AClient`` 准备期）完成，不在本纯函数里。
"""

from __future__ import annotations

from typing import Any, Optional

#: 协议库 1.0 版本串（a2a 1.0.0 ``PROTOCOL_VERSION_1_0``）。
PROTOCOL_VERSION_1_0 = "1.0"
#: 协议库 0.3 版本串（a2a 1.0.0 ``PROTOCOL_VERSION_0_3``）。
PROTOCOL_VERSION_0_3 = "0.3"
#: 协议绑定名（区分大小写，与协议库 ``TransportProtocol.JSONRPC`` 一致）。
JSONRPC_BINDING = "JSONRPC"


def _parse_version(version: str) -> Any:
    """版本串解析：非法返回 ``None``（与协议库 ``InvalidVersion`` 忽略一致）。"""
    from packaging.version import InvalidVersion, Version  # noqa: PLC0415

    try:
        return Version(version)
    except InvalidVersion:
        return None


def select_jsonrpc_interface(card: Any) -> Optional[str]:
    """从 Card 选出实际调用地址（§4.4）；无兼容接口返回 ``None``。

    ``card`` 是协议库的 proto ``AgentCard``（读 ``supported_interfaces``）；
    接口的 ``protocol_binding``、``protocol_version``、``url`` 三个字段。
    """
    interfaces = list(card.supported_interfaces)
    candidates = [i for i in interfaces if i.protocol_binding == JSONRPC_BINDING]
    if not candidates:
        return None

    # 恰为 1.0（字符串相等）。
    for i in candidates:
        if i.protocol_version == PROTOCOL_VERSION_1_0:
            return i.url

    best_gt_1_0 = None
    best_ge_0_3 = None
    best_no_version = None
    for i in candidates:
        if not i.protocol_version:
            if best_no_version is None:
                best_no_version = i
            continue
        v = _parse_version(i.protocol_version)
        if v is None:
            continue  # 非法版本串被忽略
        v10 = _parse_version(PROTOCOL_VERSION_1_0)
        v03 = _parse_version(PROTOCOL_VERSION_0_3)
        if best_gt_1_0 is None and v > v10:
            best_gt_1_0 = i
        if best_ge_0_3 is None and v >= v03:
            best_ge_0_3 = i

    chosen = best_gt_1_0 or best_ge_0_3 or best_no_version
    return chosen.url if chosen is not None else None
